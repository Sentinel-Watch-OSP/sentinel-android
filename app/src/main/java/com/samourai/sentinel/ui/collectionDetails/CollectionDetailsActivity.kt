package com.samourai.sentinel.ui.collectionDetails

import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Observer
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.IndexJumpNotice
import com.samourai.sentinel.databinding.ActivityCollectionDetailsBinding
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.collectionDetails.receive.ReceiveFragment
import com.samourai.sentinel.ui.collectionDetails.send.SendFragment
import com.samourai.sentinel.ui.collectionDetails.transactions.TransactionsFragment
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.wallet.util.XPUB
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.inject


class CollectionDetailsActivity : SentinelActivity(), TransactionsFragment.OnTabChangedListener {


    private var isFirstToast = true
    private var isTabWhirlpoolPub = false
    private var isTabPremix = false
    private lateinit var pagerAdapter: PagerAdapter
    private val receiveFragment: ReceiveFragment = ReceiveFragment()
    private val sendFragment: SendFragment = SendFragment()
    private val transactionsFragment: TransactionsFragment = TransactionsFragment()
    private var collection: PubKeyCollection? = null
    private val repository: CollectionRepository by inject(CollectionRepository::class.java)
    private lateinit var binding: ActivityCollectionDetailsBinding
    private val HARDENED = 2147483648
    private val POSTMIX_ACC = 2147483646L
    private val PREMIX_ACC = 2147483645L
    private val BADBANK_ACC = 2147483644L
    private val SWAPS_REFUND = 2147483642L
    private val SWAPS_ASB = 2147483641L

    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        binding = ActivityCollectionDetailsBinding.inflate(layoutInflater)
        val view = binding.root
        setContentView(view)
        pagerAdapter = PagerAdapter(this)
        binding.fragmentHostContainerPager.adapter = pagerAdapter
        binding.fragmentHostContainerPager.isUserInputEnabled = false

        checkIntent()
        // #291's twin: checkIntent() finish()es on a missing collection
        // and does not return, so collection!! crashed a process that
        // was restored onto this screen before the repository was read.
        // The #300 gate skips this method until the process is admitted.
        if (collection == null) {
            if (!isFinishing) finish()
            return
        }
        val receiveViewModel: CollectionDetailsViewModel by viewModels(factoryProducer = {
            CollectionDetailsViewModel.getFactory(
                    collection!!
            )
        })
        receiveViewModel.getCollections().observe(this, Observer {
            intent.extras?.getString("collection")?.let { it1 ->
                receiveViewModel.getRepository().findById(it1)?.let {
                    collection = it
                }
            }
            if (collection != null) {
                liveReceive().setCollection(collection!!)
                liveSend().setCollection(collection!!)
                // #769: a proven round moved the counters far ahead. Said
                // once, without blocking; it names no key or address.
                if (IndexJumpNotice.consume(collection!!.id)) {
                    this@CollectionDetailsActivity.showFloatingSnackBar(
                        binding.root,
                        text = getString(R.string.index_jump_notice),
                    )
                }
                // #204: per-emission refresh. This observer fires on EVERY
                // collectionsLiveData delivery (once per pubkey per sync
                // round); the fragment now guards its own pager rebuild on
                // a real pubkey-set change. The one-time entry point in
                // checkIntent() below keeps calling initViewModel directly.
                liveTx().onCollectionRefreshed(collection!!)
            } else {
                finish()
            }
        })


        liveTx().setBalance(receiveViewModel.getBalance())

        receiveViewModel.getFiatBalance().observe(this) {
            liveTx().setBalanceFiat(receiveViewModel.getFiatBalance())
        }

        binding.bottomNav.setOnNavigationItemSelectedListener { item ->
            when (item.itemId) {
                R.id.bottom_nav_receive -> {
                    if ((collectionHasOnlyNoSendPubkeys() || isTabWhirlpoolPub) && !isFirstToast) {}
                    else {
                        binding.fragmentHostContainerPager.setCurrentItem(0, true)
                    }
                    isFirstToast = false
                }

                R.id.bottom_nav_send -> {
                    if (collectionOnlyHasSingleAddresses())
                        this@CollectionDetailsActivity.showFloatingSnackBar(
                            binding.root,
                            text = "PSBT composing is not available for single addresses"
                        )
                    else
                        binding.fragmentHostContainerPager.setCurrentItem(2, true)

                }

                R.id.bottom_nav_transaction -> {
                    binding.fragmentHostContainerPager.setCurrentItem(1, true)
                }
            }
            true
        }

        binding.fragmentHostContainerPager.registerOnPageChangeCallback(object :
                ViewPager2.OnPageChangeCallback() {

            override fun onPageSelected(position: Int) {
                invalidateOptionsMenu()
                when (position) {
                    0 -> {
                        binding.bottomNav.selectedItemId = R.id.bottom_nav_receive
                    }
                    1 -> {
                        binding.bottomNav.selectedItemId = R.id.bottom_nav_transaction
                    }
                    2 -> {
                        binding.bottomNav.selectedItemId = R.id.bottom_nav_send
                    }
                }
            }

        })

        binding.fragmentHostContainerPager.visibility = View.INVISIBLE
        lifecycleScope.launch {
            delay(1)
            binding.fragmentHostContainerPager.setCurrentItem(1, false)
            binding.fragmentHostContainerPager.visibility = View.VISIBLE
        }

        val pubIndexObserver = Observer<Int> { newIndex ->
            liveReceive().setDropDownPub(newIndex)
            liveSend().setDropDownPub(newIndex)
            liveSend().setIndexPubSelector(newIndex)
        }

        liveTx().indexPubSelected.observe(this, pubIndexObserver)
    }

    override fun onBackPressed() {
        if (liveReceive().isVisible) {
            binding.fragmentHostContainerPager.setCurrentItem(1, true)
        }
        else if (liveSend().isVisible) {
            if (liveSend().onBackPressed()) {
                binding.fragmentHostContainerPager.setCurrentItem(1, true)
            }
        } else {
            super.onBackPressed()
        }
    }

    private fun collectionOnlyHasSingleAddresses(): Boolean {
        collection?.pubs?.forEach {
            if (it.type  != AddressTypes.ADDRESS)
                return false
        }

        return true
    }

    private fun collectionHasOnlyNoSendPubkeys(): Boolean {
        collection?.pubs?.forEach {
            if (it.type != AddressTypes.ADDRESS) {
                val xpub = XPUB(it.pubKey)
                xpub.decode()
                val account = xpub.child + HARDENED
                if (account != POSTMIX_ACC && account != PREMIX_ACC && account != BADBANK_ACC
                    && account != SWAPS_REFUND && account != SWAPS_ASB)
                    return false
            }
            else
                return false
        }

        return true
    }

    /**
     * #217: ViewPager2 restores a fragment under the tag "f" + position.
     * That object is not the field instance this activity constructed.
     * Before the pager has added anything, the tag is empty and the
     * field is the instance createFragment will return, so the first
     * launch still pushes state onto the object that will be shown.
     */
    private fun liveReceive(): ReceiveFragment =
        supportFragmentManager.findFragmentByTag("f0") as? ReceiveFragment ?: receiveFragment

    private fun liveSend(): SendFragment =
        supportFragmentManager.findFragmentByTag("f2") as? SendFragment ?: sendFragment

    private fun liveTx(): TransactionsFragment =
        supportFragmentManager.findFragmentByTag("f1") as? TransactionsFragment ?: transactionsFragment

    private fun checkIntent() {
        if (intent.extras != null) {
            if (intent.extras!!.containsKey("collection")) {
                repository.findById(intent.extras!!.getString("collection")!!)?.let {
                    collection = it
                }
                if (collection != null) {
                    liveReceive().setCollection(collection!!)
                    liveSend().setCollection(collection!!)
                    liveTx().initViewModel(collection!!)
                } else {
                    finish()
                }
            } else {
                finish()
                return
            }
        } else {
            finish()
            return
        }

    }

    private inner class PagerAdapter(fa: FragmentActivity) : FragmentStateAdapter(fa) {

        override fun getItemCount(): Int = 3

        override fun createFragment(position: Int): Fragment {
            // #217: these field instances are only for the first add.
            // A restored pager does not call createFragment; liveReceive,
            // liveSend and liveTx find the fragment under its tag.
            return when (position) {
                0 -> {
                    receiveFragment
                }
                1 -> {
                    transactionsFragment
                }
                else -> {
                    sendFragment
                }
            }
        }
    }

    override fun onTabChanged(position: Int) {
        if (position >= 0) {
            val pubSelected = collection?.pubs?.get(position)
            if (pubSelected?.type != AddressTypes.ADDRESS) {
                val xpub = XPUB(pubSelected?.pubKey)
                xpub.decode()
                val account = xpub.child + HARDENED
                isTabWhirlpoolPub =
                    if (account == POSTMIX_ACC || account == PREMIX_ACC || account == BADBANK_ACC ||
                        account == SWAPS_REFUND || account == SWAPS_ASB) {
                        binding.bottomNav.getMenuItem(0)?.setIcon(null)
                        binding.bottomNav.getMenuItem(0)?.setEnabled(false)
                        true
                    } else {
                        binding.bottomNav.getMenuItem(0)?.setIcon(R.drawable.ic_baseline_receive_24)
                        binding.bottomNav.getMenuItem(0)?.setEnabled(true)
                        false
                    }

                isTabPremix = if (account == PREMIX_ACC) {
                    binding.bottomNav.getMenuItem(2)?.setIcon(null)
                    binding.bottomNav.getMenuItem(2)?.setEnabled(false)
                    true
                } else {
                    binding.bottomNav.getMenuItem(2)?.setIcon(R.drawable.ic_baseline_sent_24)
                    binding.bottomNav.getMenuItem(2)?.setEnabled(true)
                    false
                }
            }
        }
        else {
            binding.bottomNav.getMenuItem(0)?.setIcon(R.drawable.ic_baseline_receive_24)
            binding.bottomNav.getMenuItem(0)?.setEnabled(true)
            binding.bottomNav.getMenuItem(2)?.setIcon(R.drawable.ic_baseline_sent_24)
            binding.bottomNav.getMenuItem(2)?.setEnabled(true)
            isTabWhirlpoolPub = false
            isTabPremix = false
        }
    }
}
