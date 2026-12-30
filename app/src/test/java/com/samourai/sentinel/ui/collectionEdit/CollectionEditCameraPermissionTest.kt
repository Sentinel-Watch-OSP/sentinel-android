package com.samourai.sentinel.ui.collectionEdit

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/**
 * #446 F1: Collection edit's ADD NEW camera ask had no grant handler,
 * so a successful permission left the screen unchanged. The rationale's
 * NO also opened a bare add-pubkey sheet with no listener. Both arms
 * now open the same wired sheet the already-granted FAB path uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionEditCameraPermissionTest {

    private lateinit var repository: CollectionRepository
    private lateinit var prefs: PrefsUtil
    private var savedAdmitted = false
    private var controller: ActivityController<CollectionEditActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        savedAdmitted = AccessFactory.getInstance(app).isSessionAdmitted
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.displaySecure = false
        repository = CollectionRepository()
        PubKeyRequests.clear()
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
                }
            )
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (GlobalContext.getOrNull() != null) stopKoin()
        PubKeyRequests.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        if (savedAdmitted) access.admitSession() else {
            val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
            field.isAccessible = true
            field.setBoolean(null, false)
        }
    }

    @Test
    fun `a granted camera ask opens the add-pubkey sheet`() {
        val activity = launch()
        activity.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        activity.supportFragmentManager.executePendingTransactions()
        assertEquals(1, pubkeySheetCount(activity))
    }

    @Test
    fun `a denied camera result still opens the add-pubkey sheet`() {
        val activity = launch()
        activity.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, pubkeySheetCount(activity))
        // The wired sheet's live scanner also toasts when the camera
        // is still refused, so do not pin the latest toast text.
        assertTrue(ShadowToast.shownToastCount() >= 1)
    }

    @Test
    fun `a cancelled camera result leaves the sheet closed`() {
        val activity = launch()
        activity.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            emptyArray(),
            intArrayOf(),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(0, pubkeySheetCount(activity))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `declining the camera rationale opens the same wired sheet`() {
        val activity = launch()
        val fab = activity.findViewById<View>(R.id.addNewPubFab)
        assertEquals(View.VISIBLE, fab.visibility)
        assertTrue(fab.performClick())
        ShadowLooper.idleMainLooper()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, pubkeySheetCount(activity))
    }

    private fun launch(): CollectionEditActivity {
        val collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(pubKey = "zpub-1", label = "Savings", type = AddressTypes.BIP84),
            ),
        )
        repository.addNew(collection)
        val intent = Intent().putExtra("collection", collection.id)
        val c = Robolectric.buildActivity(CollectionEditActivity::class.java, intent)
        controller = c
        val activity = c.setup().get()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.isFinishing)
        return activity
    }

    private fun pubkeySheetCount(activity: CollectionEditActivity): Int =
        activity.supportFragmentManager.fragments.count { it is AddNewPubKeyBottomSheet }
}
