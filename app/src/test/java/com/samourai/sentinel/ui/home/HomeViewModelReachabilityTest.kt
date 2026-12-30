package com.samourai.sentinel.ui.home

import android.app.Application
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * #779: Home's reachability listener must act on
 * [DojoReachability.current], not a dispatched snapshot that can lag
 * behind. A stale Unreachable must not overwrite a newer Reachable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HomeViewModelReachabilityTest {

    private lateinit var store: ViewModelStore

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        DojoReachability.reset()
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.enableTor = false
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                },
            )
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        SyncStateBus.syncState.value = SyncState.Idle
        if (this::store.isInitialized) store.clear()
        DojoReachability.reset()
        DojoUtility.skipAsyncPayloadRead = false
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun aStaleUnreachableSnapshotDoesNotReplaceCurrentReachable() {
        val vm = newModel()
        DojoReachability.confirmReachable(now = 20L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(DojoContact.Reachable(20L), lastContact(vm))

        vm.onDojoReachability(DojoContact.Unreachable(30L, "socks"))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            "the listener must keep the authoritative Reachable",
            DojoContact.Reachable(20L),
            lastContact(vm),
        )
        assertEquals(DojoContact.Reachable(20L), poke(vm))
    }

    @Test
    fun aStaleReachableSnapshotDoesNotReplaceCurrentUnreachable() {
        val vm = newModel()
        DojoReachability.recordTransport(IOException("socks"), now = 10L)
        shadowOf(Looper.getMainLooper()).idle()
        val standing = lastContact(vm)
        assertTrue(standing is DojoContact.Unreachable)

        vm.onDojoReachability(DojoContact.Reachable(20L))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            "the listener must keep the authoritative Unreachable",
            standing,
            lastContact(vm),
        )
        assertEquals(standing, poke(vm))
    }

    private fun newModel(): HomeViewModel {
        store = ViewModelStore()
        return ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    @Suppress("UNCHECKED_CAST")
                    return HomeViewModel() as T
                }
            },
        )[HomeViewModel::class.java]
    }

    private fun lastContact(vm: HomeViewModel): DojoContact =
        HomeViewModel::class.java.getDeclaredField("lastReachability")
            .apply { isAccessible = true }
            .get(vm) as DojoContact

    private fun poke(vm: HomeViewModel): DojoContact {
        val live = HomeViewModel::class.java.getDeclaredField("reachabilityPoke")
            .apply { isAccessible = true }
            .get(vm) as LiveData<*>
        return live.value as DojoContact
    }
}
