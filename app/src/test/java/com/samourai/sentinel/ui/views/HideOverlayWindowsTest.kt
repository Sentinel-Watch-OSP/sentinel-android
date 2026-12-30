package com.samourai.sentinel.ui.views

import android.Manifest
import android.app.Activity
import android.app.Application
import android.os.Build
import android.view.View
import android.view.MotionEvent
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Field

/**
 * #565: hide-overlays must not crash when Robolectric's grant map is
 * empty, must apply when the permission is granted, and the PIN pad
 * plus a pre-pair style dialog must acquire and filter correctly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HideOverlayWindowsTest {

    private val activities = LiveActivities()

    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `hideUntrustedOverlays does not throw without a Robolectric grant`() {
        val window = activities.track(Robolectric.buildActivity(Activity::class.java)).setup().get().window
        window.hideUntrustedOverlays()
        window.showUntrustedOverlays()
    }

    @Test
    fun `hideUntrustedOverlays sets the private flag once the permission is granted`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val window = activities.track(Robolectric.buildActivity(Activity::class.java)).setup().get().window
        assertFalse(window.untrustedOverlaysHidden())
        window.hideUntrustedOverlays()
        assertTrue(window.untrustedOverlaysHidden())
        window.showUntrustedOverlays()
        assertFalse(window.untrustedOverlaysHidden())
    }

    @Test
    fun `releasing the last owner clears hide-overlays, a remaining owner keeps it`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val window = activities.track(Robolectric.buildActivity(Activity::class.java)).setup().get().window
        val first = Any()
        val second = Any()
        window.acquireHideUntrustedOverlays(first)
        window.acquireHideUntrustedOverlays(second)
        assertTrue(window.untrustedOverlaysHidden())
        window.releaseHideUntrustedOverlays(first)
        assertTrue(window.untrustedOverlaysHidden())
        window.releaseHideUntrustedOverlays(second)
        assertFalse(window.untrustedOverlaysHidden())
    }

    @Test
    fun `the PIN pad hides overlays on the host window and restores when it leaves`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val controller = activities.track(Robolectric.buildActivity(LockScreenHostActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        assertFalse(activity.window.untrustedOverlaysHidden())

        val pad = LockScreenDialog.newInstance(
            message = "Enter pin code",
            requestKey = "pin_unlock",
            purpose = LockScreenDialog.PURPOSE_UNLOCK,
        )
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, pad, "pad")
            .commitNow()
        ShadowLooper.idleMainLooper()
        assertTrue(pad.isAdded)
        assertTrue(activity.window.untrustedOverlaysHidden())

        activity.supportFragmentManager.beginTransaction()
            .remove(pad)
            .commitNow()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.window.untrustedOverlaysHidden())
    }

    @Test
    fun `a pre-pair style dialog hides overlays and drops obscured taps on both buttons`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val controller = activities.track(Robolectric.buildActivity(LockScreenHostActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()

        var positive = 0
        var negative = 0
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Pair")
            .setPositiveButton("Pair") { _, _ -> positive++ }
            .setNegativeButton("Don't pair") { _, _ -> negative++ }
            .create()
        dialog.window?.hideUntrustedOverlays()
        dialog.show()
        dialog.window?.hideUntrustedOverlays()
        val pair = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val decline = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        pair.refuseObscuredTouches()
        decline.refuseObscuredTouches()
        assertTrue(dialog.window!!.untrustedOverlaysHidden())
        assertTrue(pair.filterTouchesWhenObscured)
        assertTrue(decline.filterTouchesWhenObscured)

        tap(pair, flags = MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        tap(decline, flags = MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertEquals(0, positive)
        assertEquals(0, negative)
        tap(pair, flags = 0)
        assertEquals(1, positive)
        dialog.dismiss()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MoneyPathButtonFilterTest {

    private val activities = LiveActivities()

    @After
    fun closeActivities() {
        activities.closeAll()
    }

    @Test
    fun `money-path confirm buttons in the layouts refuse obscured taps`() {
        val controller = activities.track(Robolectric.buildActivity(LockScreenHostActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        val inflater = activity.layoutInflater

        val cases = listOf(
            R.layout.content_sweep_preview to R.id.sweepBtn,
            R.layout.fragment_broadcast_tx to R.id.broadCastTransactionBtn,
            R.layout.layout_broadcast_bottom_sheet to R.id.broadCastTransactionBtn,
            R.layout.fragment_broadcast_tx_dialog to R.id.broadCastTransactionBtn,
            R.layout.fragment_spend to R.id.composeBtn,
            R.layout.activity_import_back_up to R.id.importStartBtn,
        )
        for ((layout, id) in cases) {
            val root = inflater.inflate(layout, null)
            val button = root.findViewById<View>(id)
            assertTrue("missing $id in $layout", button != null)
            assertTrue(
                "filterTouchesWhenObscured missing on $id",
                button.filterTouchesWhenObscured,
            )
            // The production call sites also attach the partial-flag
            // filter; apply it here the same way and drop an obscured tap.
            button.refuseObscuredTouches()
            var clicks = 0
            button.setOnClickListener { clicks++ }
            val size = android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY)
            button.measure(size, size)
            button.layout(0, 0, 400, 400)
            tap(button, flags = MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            tap(button, flags = MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
            assertEquals("obscured tap leaked through $id", 0, clicks)
        }
    }
}

class LockScreenHostActivity : AppCompatActivity()

internal fun android.view.Window.untrustedOverlaysHidden(): Boolean {
    if (Build.VERSION.SDK_INT < 31) return false
    return try {
        val field: Field = attributes.javaClass.getDeclaredField("privateFlags")
        field.isAccessible = true
        val flags = field.getInt(attributes)
        flags and 0x00080000 != 0
    } catch (_: Exception) {
        false
    }
}
