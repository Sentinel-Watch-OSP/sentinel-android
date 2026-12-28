package com.samourai.sentinel.ui.collectionDetails

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.collectionDetails.receive.ReceiveFragment
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/**
 * #879: each tab of CollectionDetailsActivity shows its own toolbar
 * overflow menu after tab switches. Receive and Transactions each call
 * setSupportActionBar on their own toolbar, and only the page on screen
 * may own the support action bar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionDetailsToolbarMenuTest {

    private val activities = LiveActivities()
    private lateinit var repository: CollectionRepository
    private lateinit var db: SentinelRoomDb
    private lateinit var collection: PubKeyCollection
    private val direct = Executor { it.run() }

    private val share = "Share"
    private val transactionsItems = listOf("View Unspent Outputs", "Rescan Xpub", "Look ahead for missed coins")

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        val prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        repository = CollectionRepository()
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { repository }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    single { TransactionsRepository() }
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { false },
                            refresh = { CollectionTxSyncResult.Indeterminate() },
                        )
                    }
                },
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `Receive shows Share again after visiting Transactions and a collection update`() {
        val a = launch()
        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "first visit to Receive")

        // An instant switch to Transactions leaves toolbarReceive as the
        // support action bar, so the Transactions items land on it.
        pager(a).setCurrentItem(1, false)
        settle()
        assertTransactionsMenu(a, "Transactions")

        // A collection update rebinds the Transactions toolbar.
        emitCollection()
        assertTransactionsMenu(a, "Transactions after a collection update")

        pager(a).setCurrentItem(0, false)
        settle()
        assertReceiveShowsShare(a, "Receive after Transactions and a collection update")

        bottomNav(a, R.id.bottom_nav_transaction)
        assertTransactionsMenu(a, "Transactions again")
        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive again")
    }

    @Test
    fun `bottom navigation keeps each tab on its own overflow menu`() {
        val a = launch()
        assertTransactionsMenu(a, "opening on Transactions")

        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive")

        bottomNav(a, R.id.bottom_nav_transaction)
        assertTransactionsMenu(a, "Transactions")
        emitCollection()
        assertTransactionsMenu(a, "Transactions after a collection update")

        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive after Transactions")

        bottomNav(a, R.id.bottom_nav_send)
        assertEquals(2, pager(a).currentItem)
        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive after Send")

        bottomNav(a, R.id.bottom_nav_transaction)
        bottomNav(a, R.id.bottom_nav_send)
        assertEquals(2, pager(a).currentItem)
        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive after Transactions and Send")

        bottomNav(a, R.id.bottom_nav_transaction)
        assertTransactionsMenu(a, "Transactions at the end")
    }

    @Test
    fun `a collection update while Receive is showing leaves Share on the Receive toolbar`() {
        val a = launch()
        bottomNav(a, R.id.bottom_nav_receive)
        emitCollection()
        assertReceiveShowsShare(a, "Receive after a collection update")

        bottomNav(a, R.id.bottom_nav_transaction)
        assertTransactionsMenu(a, "Transactions")
        bottomNav(a, R.id.bottom_nav_receive)
        assertReceiveShowsShare(a, "Receive after Transactions")
    }

    @Test
    fun `a collection update while Receive is showing leaves the Receive toolbar as the action bar`() {
        val a = launch()
        bottomNav(a, R.id.bottom_nav_receive)
        bottomNav(a, R.id.bottom_nav_transaction)
        bottomNav(a, R.id.bottom_nav_receive)
        assertSame("Receive toolbar is the support action bar", receiveToolbar(a), supportActionBarToolbar(a))

        // Transactions is off screen but still started, and the update
        // re-runs its toolbar setup. It must not take the action bar.
        assertFalse("Transactions is not resumed behind Receive", a.supportFragmentManager.findFragmentByTag("f1")!!.isResumed)
        emitCollection()

        assertSame(
            "Receive toolbar stays the support action bar after a collection update",
            receiveToolbar(a),
            supportActionBarToolbar(a),
        )
        assertReceiveShowsShare(a, "Receive after a collection update with Transactions off screen")
    }

    @Test
    fun `a collection update while Transactions is showing leaves the Transactions toolbar as the action bar`() {
        val a = launch()
        bottomNav(a, R.id.bottom_nav_receive)
        bottomNav(a, R.id.bottom_nav_transaction)
        assertSame("Transactions toolbar is the support action bar", transactionsToolbar(a), supportActionBarToolbar(a))

        // Receive is off screen but still started. A repository emission
        // hands the collection to Receive and then to Transactions, and
        // Transactions re-claims the action bar last because it is on
        // screen, which would hide a Receive toolbar setup that claimed
        // it while off screen. Delivering the collection to Receive the
        // way the activity does on each emission isolates that setup.
        val receive = a.supportFragmentManager.findFragmentByTag("f0") as ReceiveFragment
        assertFalse("Receive is not resumed behind Transactions", receive.isResumed)
        receive.setCollection(repository.findById(collection.id)!!)
        settle()

        assertSame(
            "Transactions toolbar stays the support action bar after Receive takes a collection update",
            transactionsToolbar(a),
            supportActionBarToolbar(a),
        )
        assertTransactionsMenu(a, "Transactions after Receive takes a collection update off screen")
    }

    @Test
    fun `Receive Share stays enabled while an address is shown`() {
        val a = launch()
        bottomNav(a, R.id.bottom_nav_receive)
        bottomNav(a, R.id.bottom_nav_transaction)
        emitCollection()
        bottomNav(a, R.id.bottom_nav_receive)

        val address = a.supportFragmentManager.findFragmentByTag("f0")!!.view!!
            .findViewById<TextView>(R.id.receiveAddressText).text.toString()
        val shareItem = receiveToolbar(a).menu.findItem(R.id.collection_details_share_qr)
        assertTrue("an address is shown on Receive", address.isNotBlank())
        assertTrue("Share is enabled while an address is shown", shareItem.isEnabled)
        assertEquals(listOf(share), overflowItems(receiveToolbar(a)))
    }

    private fun launch(): CollectionDetailsActivity {
        collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(
                    pubKey = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs",
                    label = "Savings",
                    type = AddressTypes.BIP84,
                ),
            ),
        )
        repository.addNew(collection)
        val intent = Intent().putExtra("collection", collection.id)
        val activity = activities
            .track(Robolectric.buildActivity(CollectionDetailsActivity::class.java, intent))
            .setup().get()
        settle()
        return activity
    }

    private fun settle() {
        ShadowLooper.idleMainLooper()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
    }

    private fun emitCollection() {
        val live = repository.findById(collection.id)!!
        repository.collectionsLiveData.value = arrayListOf(live)
        settle()
    }

    private fun pager(a: CollectionDetailsActivity): ViewPager2 =
        a.findViewById(R.id.fragmentHostContainerPager)

    private fun bottomNav(a: CollectionDetailsActivity, itemId: Int) {
        a.findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = itemId
        settle()
    }

    private fun receiveToolbar(a: CollectionDetailsActivity): Toolbar =
        a.supportFragmentManager.findFragmentByTag("f0")!!.requireView().findViewById(R.id.toolbarReceive)

    private fun transactionsToolbar(a: CollectionDetailsActivity): Toolbar =
        a.supportFragmentManager.findFragmentByTag("f1")!!.requireView().findViewById(R.id.toolbarCollectionDetails)

    private fun assertReceiveShowsShare(a: CollectionDetailsActivity, step: String) {
        assertEquals("page at $step", 0, pager(a).currentItem)
        assertEquals("Receive overflow at $step", listOf(share), overflowItems(receiveToolbar(a)))
    }

    private fun assertTransactionsMenu(a: CollectionDetailsActivity, step: String) {
        assertEquals("page at $step", 1, pager(a).currentItem)
        assertEquals("Transactions overflow at $step", transactionsItems, overflowItems(transactionsToolbar(a)))
    }

    /** Opens the toolbar overflow and returns the menu titles it shows, in order. */
    private fun overflowItems(toolbar: Toolbar): List<String> {
        var overflow: View? = null
        fun find(v: View) {
            if (v.contentDescription?.toString() == "More options") overflow = v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))
        }
        find(toolbar)
        assertTrue("overflow button is present", overflow != null)
        val before = windowRoots(toolbar).toSet()
        overflow!!.performClick()
        ShadowLooper.idleMainLooper()
        // Only the popup windows the overflow opened are read, so every
        // title in the popup counts, including one no menu should show.
        val popups = windowRoots(toolbar).filter { it !in before }
        assertTrue("overflow popup opened", popups.isNotEmpty())
        val texts = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView && v.isShown && v.text.isNotBlank()) texts.add(v.text.toString())
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        popups.forEach { walk(it) }
        toolbar.hideOverflowMenu()
        ShadowLooper.idleMainLooper()
        return texts
    }

    private fun windowRoots(view: View): List<View> {
        val wm = view.context.getSystemService(Context.WINDOW_SERVICE)
        val shadow = Shadow.extract<Any>(wm)
        val getViews = shadow.javaClass.methods.first { it.name == "getViews" && it.parameterCount == 0 }
        return (getViews.invoke(shadow) as List<*>).filterIsInstance<View>()
    }

    /**
     * The Toolbar currently installed as the activity's support action
     * bar, read from the AppCompat ToolbarActionBar wrapper.
     */
    private fun supportActionBarToolbar(a: CollectionDetailsActivity): Toolbar? {
        val actionBar = a.supportActionBar ?: return null
        val decor = actionBar.javaClass.getDeclaredField("mDecorToolbar")
            .apply { isAccessible = true }.get(actionBar) ?: return null
        return decor.javaClass.getDeclaredField("mToolbar")
            .apply { isAccessible = true }.get(decor) as? Toolbar
    }
}
