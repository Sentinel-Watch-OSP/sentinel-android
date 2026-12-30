package com.samourai.sentinel.ui.home

import android.app.Application
import android.transition.Transition
import android.view.ContextThemeWrapper
import android.view.View
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #820: the functions HomeActivity calls for the circle and the glide.
 * A later climb percent must not set visibility again, or the spin restarts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HomeSyncBannerWiringTest {

    @Test
    fun aDeterminateCircleGoesBackToSpinningAndALaterPercentDoesNotTouchIt() {
        val circle = circle()
        circle.visibility = View.INVISIBLE
        circle.isIndeterminate = false
        circle.visibility = View.VISIBLE
        assertFalse(circle.isIndeterminate)

        assertTrue(applyHomeBannerSpinner(SyncState.WaitingForTor(40), circle))
        assertTrue(circle.isIndeterminate)
        assertEquals(View.VISIBLE, circle.visibility)

        assertFalse(applyHomeBannerSpinner(SyncState.WaitingForTor(70), circle))
        assertTrue(circle.isIndeterminate)
        assertEquals(View.VISIBLE, circle.visibility)
    }

    @Test
    fun hiddenStatesPutTheCircleAwayAndSyncingBringsTheSpinBack() {
        val circle = circle()
        applyHomeBannerSpinner(SyncState.WaitingForTor(10), circle)
        assertEquals(View.VISIBLE, circle.visibility)
        assertTrue(circle.isIndeterminate)

        applyHomeBannerSpinner(SyncState.Failed("Tor is not connected."), circle)
        assertEquals(View.GONE, circle.visibility)
        assertTrue(circle.isIndeterminate)

        applyHomeBannerSpinner(SyncState.Syncing(0, 2), circle)
        assertEquals(View.VISIBLE, circle.visibility)
        assertTrue(circle.isIndeterminate)

        applyHomeBannerSpinner(SyncState.Success(1L), circle)
        assertEquals(View.GONE, circle.visibility)
        assertTrue(circle.isIndeterminate)

        applyHomeBannerSpinner(SyncState.Idle, circle)
        assertEquals(View.GONE, circle.visibility)
        assertTrue(circle.isIndeterminate)
    }

    @Test
    fun theBannerGlideExcludesTheCircle() {
        val circle = circle()
        val other = View(circle.context)
        val glide = homeBannerGlide(circle)
        assertEquals(250L, glide.duration)
        // isValidTarget is hidden from the SDK stub. Home calls excludeTarget;
        // this reads that result back.
        val valid = Transition::class.java.getMethod("isValidTarget", View::class.java)
        assertFalse(valid.invoke(glide, circle) as Boolean)
        assertTrue(valid.invoke(glide, other) as Boolean)
    }

    @Test
    fun aClimbPercentIsVisibleBeforeTheCallReturnsAndDoesNotOpenOrFinishTheBanner() {
        val live = MutableLiveData<SyncState>(SyncState.WaitingForTor(10))
        publishBootstrapLabel(live.value, 25) { live.value = it }
        assertEquals(SyncState.WaitingForTor(25), live.value)

        publishBootstrapLabel(live.value, 25) { live.value = SyncState.WaitingForTor(99) }
        assertEquals(SyncState.WaitingForTor(25), live.value)

        publishBootstrapLabel(SyncState.Idle, 30) { live.value = it }
        assertEquals(SyncState.WaitingForTor(25), live.value)

        publishBootstrapLabel(live.value, 100) { live.value = it }
        assertEquals(SyncState.WaitingForTor(25), live.value)

        val syncing = MutableLiveData<SyncState>(SyncState.Syncing(0, 1))
        publishBootstrapLabel(syncing.value, 40) { syncing.value = it }
        assertTrue(syncing.value is SyncState.Syncing)
    }

    private fun circle(): CircularProgressIndicator {
        val themed = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.AppThemeV3,
        )
        return CircularProgressIndicator(themed)
    }
}
