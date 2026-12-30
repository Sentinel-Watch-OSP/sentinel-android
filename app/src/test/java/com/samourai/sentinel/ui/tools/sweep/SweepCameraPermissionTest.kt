package com.samourai.sentinel.ui.tools.sweep

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/**
 * #446 F2: the sweep key-entry camera ask had no grant handler, and
 * the rationale's NO opened the add-pubkey sheet in the middle of a
 * sweep. A grant now opens the private-key scanner; a refusal stays
 * on the sweep screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SweepCameraPermissionTest {

    private var controller: ActivityController<HostActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        startKoin {
            androidContext(app)
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a granted camera ask opens the private-key scanner`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        fragment.parentFragmentManager.executePendingTransactions()
        assertEquals(1, scannerCount(fragment))
        assertEquals(0, pubkeySheetCount(fragment))
    }

    @Test
    fun `a denied camera result stays on the sweep screen`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertEquals(0, scannerCount(fragment))
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(
            fragment.getString(R.string.camera_permission_denied),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a cancelled camera result does not open a sheet`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            emptyArray(),
            intArrayOf(),
        )
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertEquals(0, scannerCount(fragment))
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `declining the camera rationale stays on the sweep screen`() {
        val fragment = launch()
        fragment.askCameraPermission()
        ShadowLooper.idleMainLooper()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertEquals(0, scannerCount(fragment))
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(
            fragment.getString(R.string.camera_permission_denied),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    private fun launch(): SweepKeyEntryFragment {
        val c = Robolectric.buildActivity(HostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SweepKeyEntryFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(HostActivity.CONTAINER_ID, fragment, "sweep_entry")
            .commitNow()
        ShadowLooper.idleMainLooper()
        return fragment
    }

    private fun scannerCount(fragment: SweepKeyEntryFragment): Int =
        fragment.parentFragmentManager.fragments.count { it is ScanPrivKeyFragment }

    private fun pubkeySheetCount(fragment: SweepKeyEntryFragment): Int =
        fragment.parentFragmentManager.fragments.count { it is AddNewPubKeyBottomSheet } +
            fragment.childFragmentManager.fragments.count { it is AddNewPubKeyBottomSheet }

    class HostActivity : AppCompatActivity() {
        companion object {
            const val CONTAINER_ID = 0x5EED0446
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(FrameLayout(this).apply { id = CONTAINER_ID })
        }
    }
}
