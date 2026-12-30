package com.samourai.sentinel.ui.collectionDetails

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.snackbar.Snackbar
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.data.repository.IndexJumpNotice
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowLooper

/**
 * #769: a proven round that moves the counters far past the receive gap
 * applies at once and tells the user once, on the collection screen,
 * without blocking it. The notice names no key, address or host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IndexJumpNoticeScreenTest {

    private val activities = LiveActivities()
    private lateinit var repository: CollectionRepository
    private var savedAdmitted = false
    private val direct = Executor { it.run() }
    private lateinit var db: SentinelRoomDb

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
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
        IndexJumpNotice.clearAll()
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
            IndexJumpNotice.clearAll()
            val app = ApplicationProvider.getApplicationContext<Application>()
            val access = AccessFactory.getInstance(app)
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        }
    }

    @Test
    fun `a recorded jump shows the notice once and consumes it`() {
        val id = storedCollection()
        IndexJumpNotice.record(id)

        val activity = launch(id)

        val bar = visibleFloatingSnackBar(activity)
        assertNotNull(bar)
        assertEquals(
            activity.getString(R.string.index_jump_notice),
            bar!!.view.findViewById<TextView>(R.id.mainText)?.text?.toString(),
        )
        assertFalse("the notice is consumed", IndexJumpNotice.consume(id))
    }

    @Test
    fun `no recorded jump shows no notice`() {
        val id = storedCollection()

        val activity = launch(id)

        assertNull(visibleFloatingSnackBar(activity))
    }

    private fun launch(id: String): CollectionDetailsActivity {
        val intent = Intent().putExtra("collection", id)
        val activity = activities
            .track(Robolectric.buildActivity(CollectionDetailsActivity::class.java, intent))
            .setup().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private fun storedCollection(): String {
        val collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(pubKey = "zpub-1", label = "Savings", type = AddressTypes.ADDRESS),
            ),
        )
        repository.addNew(collection)
        return collection.id
    }

    private fun visibleFloatingSnackBar(activity: CollectionDetailsActivity): Snackbar? {
        val found = ArrayList<Snackbar>()
        fun walk(view: View) {
            val tagged = view.getTag(R.id.floating_snackbar) as? Snackbar
            if (tagged != null && tagged.isShown && tagged.view.isShown) found.add(tagged)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return found.firstOrNull()
    }
}
