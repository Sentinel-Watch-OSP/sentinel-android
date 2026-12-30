package com.samourai.sentinel.ui.collectionDetails.transactions

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.data.PubKeyModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.samourai.sentinel.R
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.databinding.FragmentTransactionsBinding
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.home.homeFiatLine
import com.samourai.sentinel.ui.home.presentFiatLine
import com.samourai.sentinel.ui.collectionEdit.CollectionEditActivity
import com.samourai.sentinel.ui.dojo.PubKeyRescanner
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.utxos.UtxosActivity
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.ui.dojo.gapprobe.ChainGap
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondAddress
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.ui.dojo.gapprobe.FoundReadHealth
import com.samourai.sentinel.ui.dojo.gapprobe.gapReportClip
import com.samourai.sentinel.ui.dojo.gapprobe.GapProbeDialogs
import com.samourai.sentinel.ui.dojo.gapprobe.chainGaps
import com.samourai.sentinel.ui.dojo.gapprobe.gapMenuTitle
import com.samourai.sentinel.ui.dojo.gapprobe.GAP_REPORT_KEY_WARNING
import com.samourai.sentinel.ui.dojo.gapprobe.gapReportText
import com.samourai.sentinel.ui.dojo.gapprobe.isProbeable
import com.samourai.sentinel.ui.dojo.gapprobe.liveFor
import com.samourai.sentinel.ui.dojo.gapprobe.neededLookahead
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.figuresFor
import org.koin.java.KoinJavaComponent.inject
import java.text.DecimalFormat


class TransactionsFragment : Fragment() {

    private lateinit var fiatBalanceLiveData: LiveData<String>
    private lateinit var balanceLiveData: LiveData<Long>
    private val transactionsViewModel: TransactionsViewModel by viewModels()
    private var watchingFound = false
    private lateinit var collection: PubKeyCollection
    private val monetaryUtil: MonetaryUtil by inject(MonetaryUtil::class.java)
    private var _binding: FragmentTransactionsBinding? = null
    private val binding get() = _binding!!
    private val prefsUtil: com.samourai.sentinel.ui.utils.PrefsUtil by inject(com.samourai.sentinel.ui.utils.PrefsUtil::class.java)
    private val exchangeRateRepository: ExchangeRateRepository by inject(ExchangeRateRepository::class.java)
    val indexPubSelected: MutableLiveData<Int> by lazy { MutableLiveData<Int>() }
    val df = DecimalFormat("#")
    private var tabChangeListener: OnTabChangedListener? = null

    // #204: pager wiring state. The tab pager is wired ONCE (onViewCreated)
    // and rebuilt ONLY when the pubkey set actually changes. The previous
    // shape re-ran the full wiring on EVERY collectionsLiveData emission
    // (once per pubkey per sync round): that tore down all tab lists
    // mid-sync, stacked one TabLayoutMediator per emission - each re-attach
    // re-selected tab 0, the "rolls back to All" bug - and stacked duplicate
    // tab-selected listeners.
    private var tabMediator: TabLayoutMediator? = null
    private var pagerWired = false
    private var lastPubsFingerprint: String? = null


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTransactionsBinding.inflate(inflater, container, false)
        val view = binding.root
        df.minimumIntegerDigits = 1
        df.minimumFractionDigits = 8
        df.maximumFractionDigits = 8

        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), R.color.mpm_black)
        requireActivity().window.navigationBarColor = ContextCompat.getColor(requireContext(), R.color.grey_homeActivity)

        initViewModel()

        setUpToolBar()
    }

    /**
     * #204: ONE-TIME wiring of the tab pager, run from onViewCreated. The
     * per-emission entry point (initViewModel(PubKeyCollection)) guards on
     * pagerWired so a re-delivery can never land here twice.
     */
    private fun initViewModel() {
        transactionsViewModel.setCollection(collection)
        if (!watchingFound) {
            watchingFound = true
            watchFoundAddresses()
        }

        // #284: tab pages are children of THIS fragment. Hosting them on
        // the activity (the #181 bug) lets the pager bind a page before
        // its view exists; that page then never rebinds, so the balance
        // (this fragment) shows and the tx list stays empty until the
        // screen is destroyed and recreated.
        binding.txViewPager.adapter = CollectionPubKeysViewpager(this, collection)
        binding.txViewPager.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.grey_homeActivity))
        binding.txViewPager.offscreenPageLimit = 5

        tabMediator = TabLayoutMediator(binding.tabLayout, binding.txViewPager) { tab, position ->
            if (collection.isImportFromWallet) {
                when (position) {
                    0 -> tab.text = "All"
                    1 -> tab.text = "Deposit"
                    2 -> tab.text = "Premix"
                    3 -> tab.text = "Postmix"
                    4 -> tab.text = "Badbank"
                }
            }
            else {
                if (position == 0)
                    tab.text = "All"
                else
                    tab.text = collection.pubs[position - 1].label
            }
        }.also { it.attach() }


        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab:
                                       TabLayout.Tab
            ) {
                if (tabChangeListener != null)
                    tabChangeListener?.onTabChanged(tab?.position!!-1)
                indexPubSelected.value = tab?.position!!
                setBalance(tab.position-1)
            }

            override fun onTabUnselected(tab:
                                         TabLayout.Tab
            ) {
            }

            override fun onTabReselected(tab:
                                         TabLayout.Tab
            ) {
            }

        })

        balanceLiveData.observe(viewLifecycleOwner) {
            if (it != null) {
                // #301: single render path. The VM emission is the change
                // signal (collections AND do-not-spend marks now - see
                // CollectionDetailsViewModel.getBalance); setBalance
                // re-derives the figure for the SELECTED tab. The previous
                // shape rendered the raw LiveData value first, then
                // re-rendered "All" (-1): two writes per emission,
                // tab-blind, whichever landed last won.
                setBalance(indexPubSelected.value?.minus(1) ?: -1)
            }
        }

        binding.collectionBalanceBtc.setOnLongClickListener {
            goToUTXOActivity()
            true
        }

        // Tap to cycle BTC -> sats -> masked -> BTC (same global mode as home).
        binding.collectionBalanceBtc.setOnClickListener {
            prefsUtil.balanceDisplayMode =
                BalanceDisplayMode.fromString(prefsUtil.balanceDisplayMode).next().name
            if (indexPubSelected.value != null)
                setBalance(indexPubSelected.value!! - 1)
            else
                setBalance(-1)
        }

        binding.collectionBalanceFiat.setOnLongClickListener {
            goToUTXOActivity()
            true
        }

        binding.collectionBalanceFiat.visibility =
            if (BalanceDisplayFormatter.showsFiat(
                    BalanceDisplayMode.fromString(prefsUtil.balanceDisplayMode),
                    balanceHiddenByStreetMode(),
                    prefsUtil.fiatDisabled == true
                )
            ) View.VISIBLE else View.GONE
        fiatBalanceLiveData.observe(viewLifecycleOwner, Observer {
            if (isAdded) setBalance(indexPubSelected.value?.minus(1) ?: -1)
        })
        transactionsViewModel.getMessage().observe(
            this.viewLifecycleOwner
        ) {
            if (it != "null")
                (requireActivity() as AppCompatActivity)
                    .showFloatingSnackBar(binding.collectionBalanceBtc, "Error : $it")
        }

        pagerWired = true
        lastPubsFingerprint = pubsFingerprint(collection)
    }

    private fun goToUTXOActivity() {
        startActivityForResult(Intent(context, UtxosActivity::class.java).apply {
            putExtra("collection", collection.id)
            putExtra("indexPub", indexPubSelected.value)
        }, EDIT_REQUEST_ID)
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is OnTabChangedListener) {
            tabChangeListener = context
        } else {
            throw ClassCastException("$context must implement OnButtonClickListener")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    override fun onResume() {
        if (indexPubSelected.value != null)
            setBalance(indexPubSelected.value!!-1)
        else
            setBalance(-1)
        super.onResume()
        // #879: selecting the Transactions tab resumes this page, so
        // this is where its toolbar becomes the support action bar.
        if (_binding != null && ::collection.isInitialized) {
            setUpToolBar()
            activity?.invalidateOptionsMenu()
        }
    }

    /**
     * #301: every branch derives from the one derivation
     * (SpendableBalance.kt) - previously three inline subtractions that
     * disagreed with the other surfaces at the edges. The frozen half of
     * the figures feeds the caption under the header.
     */
    fun setBalance(pubkeyIndex: Int) {
        //Handle deposit tab in collection imported from wallet
        if (collection.isImportFromWallet && pubkeyIndex == 0) {
            val depositPubs = collection.pubs.filter { pub ->
                pub.label.lowercase().contains("deposit")
            }
            val figures = figuresFor(depositPubs)
            renderBalance(figures.spendable)
            renderFrozenCaption(figures.frozen)
        }
        else {
            if (pubkeyIndex != -1) {
                val figures = figuresFor(collection.pubs[pubkeyIndex])
                renderBalance(figures.spendable)
                renderFrozenCaption(figures.frozen)
            } else {
                //Handle "All" tab
                val figures = figuresFor(collection)
                renderBalance(figures.spendable)
                renderFrozenCaption(figures.frozen)
            }
        }
    }

    /** Street Mode hides this header. The decision lives in one helper. */
    private fun balanceHiddenByStreetMode(): Boolean =
        StreetModeDisplay.masks(prefsUtil.streetMode == true, StreetModeDisplay.Surface.BALANCE)

    /**
     * Single render point for the collection balance. Honors the global
     * display mode (BTC / sats / masked) and street mode, which always masks.
     */
    private fun renderBalance(sats: Long) {
        val mode =
            if (balanceHiddenByStreetMode())
                BalanceDisplayMode.MASKED
            else
                BalanceDisplayMode.fromString(prefsUtil.balanceDisplayMode)
        binding.collectionBalanceBtc.text =
            BalanceDisplayFormatter.format(sats, mode)
        val showFiat = BalanceDisplayFormatter.showsFiat(
            mode, balanceHiddenByStreetMode(), prefsUtil.fiatDisabled == true
        )
        val fiat = if (!showFiat || mode == BalanceDisplayMode.MASKED) {
            ""
        } else {
            getFiatBalance(sats, exchangeRateRepository.getRateLive().value)
        }
        val line = presentFiatLine(showFiat, fiat)
        if (!line.visible) {
            binding.collectionBalanceFiat.text = line.text
            binding.collectionBalanceFiat.visibility = View.GONE
        } else {
            binding.collectionBalanceFiat.text = line.text
            binding.collectionBalanceFiat.visibility = View.VISIBLE
        }
    }

    /**
     * #301: "x BTC frozen (do not spend)" caption under the details
     * header, same contract as the Home caption: shown only while some
     * coin is marked, rendered in the active display mode, hidden
     * entirely in street/masked modes - the frozen sum is balance
     * information of the same class as the figure above it.
     */
    private fun renderFrozenCaption(frozen: Long) {
        val mode =
            if (balanceHiddenByStreetMode())
                BalanceDisplayMode.MASKED
            else
                BalanceDisplayMode.fromString(prefsUtil.balanceDisplayMode)
        if (frozen <= 0L || mode == BalanceDisplayMode.MASKED) {
            binding.collectionFrozenTxt.visibility = View.GONE
            binding.collectionFrozenTxt.text = ""
            return
        }
        binding.collectionFrozenTxt.visibility = View.VISIBLE
        binding.collectionFrozenTxt.text = when (mode) {
            BalanceDisplayMode.SATS -> String.format(
                java.util.Locale.US, "%,d sats frozen (do not spend)", frozen
            )
            else -> "${MonetaryUtil.getInstance().getBTCDecimalFormat(frozen)} BTC frozen (do not spend)"
        }
    }

    private fun getFiatBalance(balance: Long?, rate: ExchangeRateRepository.Rate?): String =
        homeFiatLine(
            fiatDisabled = prefsUtil.fiatDisabled == true,
            balanceSats = balance,
            rate = rate,
        ) { value ->
            MonetaryUtil.getInstance().getFiatFormat(prefsUtil.selectedCurrency).format(value)
        }

    private fun setUpToolBar() {
        // #879: only the page on screen owns the support action bar.
        // Collection updates re-run this on every emission, including
        // while Transactions is off screen behind Receive or Send.
        // onResume claims it when Transactions shows.
        if (isResumed && _binding != null) {
            (activity as SentinelActivity).setSupportActionBar(binding.toolbarCollectionDetails)
            (activity as SentinelActivity).supportActionBar?.setDisplayHomeAsUpEnabled(true)
        }
        binding.toolbarCollectionDetails.title = collection.collectionLabel
        binding.toolbarCollectionDetails.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.mpm_black))
        setBalance(-1)
    }

    /**
     * #204: per-emission entry. The activity's collectionsLiveData observer
     * delivers the live collection on EVERY emission - once per pubkey per
     * sync round (CollectionRepository.update -> sync -> emit), plus
     * background websocket refetches - and each delivery used to re-run the
     * full pager wiring. Now: always swap the live pointer so balance
     * reads see the fresh object, but rebuild the pager ONLY when
     * the pubkey set actually changed (count / order / labels / import
     * flag). Balance-only refreshes leave the pager, tabs, lists and scroll
     * untouched - no teardown, no mediator stacking, no snap back to "All".
     */
    fun initViewModel(collection: PubKeyCollection) {
        val fingerprint = pubsFingerprint(collection)
        val pubsChanged = fingerprint != lastPubsFingerprint
        this.collection = collection
        this.lastPubsFingerprint = fingerprint
        // #217: a restored fragment is added before its view exists.
        // The binding work waits for onViewCreated, which calls the
        // private initViewModel once this field is set.
        if (view != null) {
            transactionsViewModel.setCollection(collection)
            if (!pagerWired) {
                // Emission arrived after attach but before onViewCreated.
                initViewModel()
            } else if (pubsChanged) {
                rebuildPager()
            }
            setUpToolBar()
            activity?.invalidateOptionsMenu()
        }
    }

    /**
     * #204: per-emission alias for CollectionDetailsActivity's observer
     * call site, so the hot path stays greppable against the one-time
     * checkIntent entry (which keeps calling initViewModel directly).
     */
    fun onCollectionRefreshed(collection: PubKeyCollection) = initViewModel(collection)

    /**
     * #204: real pubkey-set change (add / remove / relabel / reorder).
     * Follows the TabLayoutMediator contract (material 1.4.0-beta01,
     * verified in-tree): detach() before swapping the pager adapter,
     * attach() after - attach() re-captures the new adapter and
     * repopulates the tab strip on its own. The user's selected tab is
     * captured before the swap and restored after (clamped if the new
     * set is smaller), so a refresh mid-edit no longer snaps to "All".
     */
    private fun rebuildPager() {
        val currentTab = binding.txViewPager.currentItem
        tabMediator?.detach()
        binding.txViewPager.adapter = CollectionPubKeysViewpager(this, collection)
        val newItemCount = binding.txViewPager.adapter?.itemCount ?: 0
        if (currentTab < newItemCount) {
            binding.txViewPager.setCurrentItem(currentTab, false)
        }
        tabMediator?.attach()
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        inflater.inflate(R.menu.collection_detail_transaction_menu, menu)
        super.onCreateOptionsMenu(menu, inflater)
    }

    /** Gap probe: the selected account, or null on the All tab. */
    private fun selectedPub(): PubKeyModel? {
        val position = indexPubSelected.value ?: 0
        return if (position >= 1) collection.pubs.getOrNull(position - 1) else null
    }

    /** Accounts the gap warning applies to: the selected one, or all on the All tab. */
    private fun gapsByPub(): List<Pair<PubKeyModel, List<ChainGap>>> {
        val entries = foundEntries
        val pubs = selectedPub()?.let { listOf(it) } ?: collection.pubs
        return pubs.mapNotNull { pub ->
            chainGaps(pub, liveFor(entries, collection.id, pub)).takeIf { it.isNotEmpty() }?.let { pub to it }
        }
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)
        val warning = menu.findItem(R.id.collection_details_gap_warning) ?: return
        val gaps = if (::collection.isInitialized) gapsByPub() else emptyList()
        warning.isVisible = gaps.isNotEmpty()
        if (gaps.isNotEmpty()) {
            warning.title = gapMenuTitle(gaps.maxOf { neededLookahead(it.second) })
        }
        menu.findItem(R.id.collection_details_gap_forget)?.isVisible =
            ::collection.isInitialized && storedFoundInScope().isNotEmpty()
        menu.findItem(R.id.collection_details_gap_probe)?.isVisible =
            ::collection.isInitialized && collection.pubs.any { isProbeable(it) }
    }

    /** Stored found addresses of the selected account, or of the whole collection on the All tab. */
    private fun storedFoundInScope(): List<FoundBeyondAddress> {
        val pubKeys = (selectedPub()?.let { listOf(it) } ?: collection.pubs).map { it.pubKey }.toSet()
        return foundEntries.filter { it.collectionId == collection.id && it.pubKey in pubKeys }
    }

    private fun forgetFoundAddresses() {
        val pubs = selectedPub()?.let { listOf(it) } ?: collection.pubs
        GapProbeDialogs.confirmForget(
            requireActivity() as SentinelActivity,
            collection.id,
            pubs,
            storedFoundInScope().size,
        )
    }

    private fun startGapProbe() {
        val activity = requireActivity() as SentinelActivity
        val selected = selectedPub()
        if (selected != null) {
            GapProbeDialogs.confirmAndRun(activity, selected, collection.id)
            return
        }
        GapProbeDialogs.pickAndRun(activity, GapProbeDialogs.targetsFrom(listOf(collection)))
    }

    private fun showGapReport() {
        // One report per account, so on the All tab each key stays with
        // its own numbers. Copy and Share send only this text; the
        // warning about the public key stays on the screen.
        val shown = gapsByPub()
        val text = shown.joinToString("\n\n") { (pub, gaps) -> gapReportText(pub, gaps) }
        if (text.isEmpty()) return
        // A failed read of the found addresses on the last refresh is said
        // on screen only; the copied report is for the operator.
        val unavailable = shown.any { (pub, _) -> FoundReadHealth.isUnavailable(collection.id, pub.pubKey) }
        val notice = if (unavailable) getString(R.string.gap_found_unavailable) + "\n\n" else ""
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.gap_probe_menu))
            .setMessage(notice + GAP_REPORT_KEY_WARNING + "\n\n" + text)
            .setPositiveButton(getString(R.string.gap_report_copy)) { _, _ ->
                val clipboard = requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(gapReportClip(text))
                Toast.makeText(requireContext(), getString(R.string.gap_report_copied), Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(getString(R.string.gap_report_share)) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(send, null))
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private var foundEntries: List<FoundBeyondAddress> = emptyList()

    /** Re-checks the warning item whenever the stored found addresses change. */
    private fun watchFoundAddresses() {
        viewLifecycleOwner.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { FoundBeyondStore.shared.load(); true } catch (e: Exception) { false }
            }
            if (!ok) return@launch
            FoundBeyondStore.shared.entries.collect {
                foundEntries = it
                activity?.invalidateOptionsMenu()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {

        if (item.itemId == R.id.collection_details_transaction_edit_option) {
            startActivityForResult(Intent(context, CollectionEditActivity::class.java).apply {
                putExtra("collection", collection.id)
            }, EDIT_REQUEST_ID)
            return true
        }
        if (item.itemId == R.id.collection_details_transaction_utxos) {
            startActivityForResult(Intent(context, UtxosActivity::class.java).apply {
                putExtra("collection", collection.id)
                putExtra("indexPub", indexPubSelected.value)
            }, EDIT_REQUEST_ID)
            return true
        }
        if (item.itemId == R.id.collection_details_gap_probe) {
            startGapProbe()
            return true
        }
        if (item.itemId == R.id.collection_details_gap_warning) {
            showGapReport()
            return true
        }
        if (item.itemId == R.id.collection_details_gap_forget) {
            forgetFoundAddresses()
            return true
        }
        if (item.itemId == R.id.collection_details_transaction_rescan) {
            // Every key in this collection: a missing balance is noticed here,
            // and the user has no reason to know which key the Dojo is missing.
            PubKeyRescanner.confirmAndRescan(
                requireActivity() as SentinelActivity,
                collection.pubs,
                listOf(collection.id)
            )
            return true
        }

        return super.onOptionsItemSelected(item)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // Save returns RESULT_OK after the live collection is updated.
        // Rebind on this frame so the title and tabs show the edit
        // without waiting for the async payload write to emit.
        if (requestCode == EDIT_REQUEST_ID && resultCode == Activity.RESULT_OK &&
            view != null && ::collection.isInitialized
        ) {
            onCollectionRefreshed(collection)
        }
    }

    fun setBalance(balance: LiveData<Long>) {
        this.balanceLiveData = balance
    }

    fun setBalanceFiat(fiatBalance: LiveData<String>) {
        this.fiatBalanceLiveData = fiatBalance

    }

    companion object {
        const val EDIT_REQUEST_ID = 11

        /**
         * #204: everything that determines the tab pager's SHAPE - tab
         * count, order, and labels. Deliberately excludes balance,
         * lastRefreshed, account_index and change_index: those mutate on
         * every sync emission (they are the bug trigger), and none of them
         * alter the tab strip.
         */
        internal fun pubsFingerprint(collection: PubKeyCollection): String {
            val sb = StringBuilder()
            sb.append(if (collection.isImportFromWallet) "W|" else "K|")
            collection.pubs.forEach {
                sb.append(it.pubKey).append(' ')
                sb.append(it.label).append('\u0000')
            }
            return sb.toString()
        }
    }

    private class CollectionPubKeysViewpager(
        fragment: Fragment,
        private val collection: PubKeyCollection,

        ) : FragmentStateAdapter(fragment) {
        override fun createFragment(position: Int): Fragment {
            return TransactionsListFragment.newInstance(position, collection)
        }

        override fun getItemCount(): Int {
            return if (collection.isImportFromWallet)
                collection.pubs.size - 1
            else
                collection.pubs.size + 1
        }
    }

    interface OnTabChangedListener {
        fun onTabChanged(position: Int)
    }
}
