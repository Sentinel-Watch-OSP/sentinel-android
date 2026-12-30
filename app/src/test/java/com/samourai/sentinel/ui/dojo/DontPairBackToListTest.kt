package com.samourai.sentinel.ui.dojo

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoBayTestVectors.ThrowawayPayNym
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * DON'T PAIR on a listing picked from Community Dojos closes only the
 * pre-pair dialog: the list is still open, the same list (nothing
 * fetched or reloaded), nothing is saved, and picking again opens a
 * fresh pre-pair dialog. Throwaway test-only codes; the onions are
 * placeholders. Tor is set to ready in the state only: nothing starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DontPairBackToListTest {

    private val activities = LiveActivities()

    private lateinit var prefs: PrefsUtil
    private val owner = ThrowawayPayNym(51)

    /**
     * #783: a checksummed v3 onion label (version byte 3, SHA3-256
     * checksum, fixed test-only pubkey), so [setUp]'s custom directory
     * address validates and the refusal path engages. The old
     * "d".repeat(56) label was BAD_ONION, effectiveBaseUrl silently
     * fell back to the default directory, expectedCode returned the
     * built-in code, and connectTorThenFetch() ran a second directory
     * load (and a real fetch) behind the test's back.
     */
    private val throwawayOnion =
        "http://aebagbafaydqqcikbmga2dqpcaireeyuculbogazdinryhi6d4qcmeqd.onion/test"

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = true
        // A custom directory saved without its operator code is refused
        // before anything is requested: the list opens with no fetch and
        // no Tor start, which keeps this test off the network. The label
        // is a real v3 shape (see throwawayOnion), so it validates.
        prefs.dojoBayUrl = "$throwawayOnion/"
        prefs.dojoBayPinnedCode = null
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                }
            )
        }
        setTorReady()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            GlobalContext.getOrNull()?.let { stopKoin() }
        }
    }

    private fun setTorReady() {
        val f = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(SentinelTorManager) as MutableLiveData<TorState>).value =
            TorState().apply { state = EnumTorState.ON; progressIndicator = 100 }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /**
     * #783: idle() runs one pass of posted runnables. A runnable that
     * posts another one (fragment transactions, show() flushing
     * deferred lifecycle work) needs more than one pass, and a second
     * loadCacheThenFetch left over from an earlier show() used to
     * tick directoryLoads after the assertion had read it. Drain the
     * looper until it stays idle, then let the caller assert on the
     * settled count.
     */
    private fun settle() {
        val shadow = shadowOf(Looper.getMainLooper())
        var drained = 0
        while (!shadow.isIdle && drained < 100) {
            shadow.idle()
            drained++
        }
        assertTrue("main looper did not settle after $drained passes", shadow.isIdle)
    }

    private fun listing(): CheckedDojo {
        val node = CommunityDojoNode(
            id = "dontpair" + owner.code.takeLast(4), network = "testnet", name = "Test Dojo", status = "active",
            paymentCode = owner.code, payload = DojoBayTestVectors.testPayload(),
            signed = owner.listing(DojoBayTestVectors.TEST_PAIRING_JSON),
        )
        return CheckedDojo(node, DojoBaySignatures.checkNode(node)).also { assertNotNull(it.verified) }
    }

    private fun pick(list: CommunityDojoListBottomSheet, item: CheckedDojo) {
        CommunityDojoListBottomSheet::class.java
            .getDeclaredMethod("selectListing", CheckedDojo::class.java)
            .apply { isAccessible = true }
            .invoke(list, item)
        idle()
    }

    private fun prePairDialog(): AlertDialog {
        val d = ShadowDialog.getLatestDialog()
        assertTrue("the pre-pair dialog is showing", d is AlertDialog && d.isShowing)
        return d as AlertDialog
    }

    private fun openList(): Pair<DojoConfigureBottomSheet, CommunityDojoListBottomSheet> {
        val controller = activities.track(Robolectric.buildActivity(AppCompatActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        val sheet = DojoConfigureBottomSheet.newInstance("dont_pair_test")
        sheet.show(activity.supportFragmentManager, "dojo_configure")
        idle()
        CommunityDojoListBottomSheet().show(
            sheet.childFragmentManager, DojoConfigureBottomSheet.COMMUNITY_DOJO_LIST_TAG
        )
        idle()
        val list = sheet.childFragmentManager
            .findFragmentByTag(DojoConfigureBottomSheet.COMMUNITY_DOJO_LIST_TAG) as CommunityDojoListBottomSheet
        assertTrue(list.dialog?.isShowing == true)
        return sheet to list
    }

    private fun assertNothingSaved() {
        assertNull(prefs.dojoTrustedSignerCode)
        assertNull(prefs.dojoTrustedSignerUrl)
        assertNull(prefs.dojoDisplayUrl)
        assertNull(prefs.dojoDisplayName)
        assertNull(prefs.apiEndPointTor)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `DON'T PAIR closes only the dialog and leaves the same list open with nothing saved`() {
        val (sheet, list) = openList()
        val listView = list.requireView()

        pick(list, listing())
        prePairDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()

        // The configure sheet and the list are still up, the list is the
        // same fragment with the same view, and it did not load again.
        settle()
        assertTrue(sheet.isAdded && sheet.dialog?.isShowing == true)
        assertSame(list, sheet.childFragmentManager.findFragmentByTag(DojoConfigureBottomSheet.COMMUNITY_DOJO_LIST_TAG))
        assertTrue(list.isAdded && list.dialog?.isShowing == true)
        assertSame(listView, list.requireView())
        // #783: a fresh open with no operator code performs exactly one
        // directory load (loadCacheThenFetch; refusedWithoutCode stops
        // the fetch before connectTorThenFetch). The count is read only
        // after the looper is drained, so a runnable left over from a
        // previous step can neither land a second load before the
        // assertion nor after it.
        assertEquals(1, list.directoryLoads)
        // Back on the first page, not the camera.
        assertEquals(0, sheet.requireView().findViewById<ViewPager2>(R.id.pager).currentItem)
        assertNothingSaved()
    }

    @Test
    fun `a fresh open performs exactly one directory load`() {
        // #783: pins the load count so the test above cannot pass by
        // accident on a double load. Same refusal path as every test
        // here (custom address, no operator code): one cache load, no
        // fetch, no Tor start.
        val (_, list) = openList()
        settle()
        assertEquals(1, list.directoryLoads)
    }


    @Test
    fun `picking again after DON'T PAIR opens a fresh pre-pair dialog`() {
        val (_, list) = openList()
        pick(list, listing())
        val first = prePairDialog()
        first.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()

        pick(list, listing())
        val second = prePairDialog()
        assertTrue(second !== first)
        second.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(list.dialog?.isShowing == true)
        assertNothingSaved()
    }
}
