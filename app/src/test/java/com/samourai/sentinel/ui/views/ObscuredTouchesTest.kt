package com.samourai.sentinel.ui.views

import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import com.samourai.sentinel.test.LiveActivities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.app.Activity
import android.widget.FrameLayout
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #565: the security touch filter must drop both a fully covered
 * window and (API 29+) a partly covered one, and still deliver a
 * clean tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ObscuredTouchesTest {

    private val activities = LiveActivities()

    @After
    fun closeActivities() {
        activities.closeAll()
    }

    @Test
    fun `a clean tap on a protected button still clicks`() {
        val btn = protectedButton()
        var clicks = 0
        btn.setOnClickListener { clicks++ }
        tap(btn, flags = 0)
        assertEquals(1, clicks)
    }

    @Test
    fun `a fully obscured tap does not click`() {
        val btn = protectedButton()
        var clicks = 0
        btn.setOnClickListener { clicks++ }
        tap(btn, flags = MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        assertEquals(0, clicks)
    }

    @Test
    fun `a partially obscured tap does not click on API 29+`() {
        val btn = protectedButton()
        var clicks = 0
        btn.setOnClickListener { clicks++ }
        tap(btn, flags = MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertEquals(0, clicks)
    }

    @Test
    fun `isFromObscuredWindow sees both flags`() {
        assertFalse(event(MotionEvent.ACTION_DOWN, 0).isFromObscuredWindow())
        assertTrue(
            event(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
                .isFromObscuredWindow(),
        )
        assertTrue(
            event(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                .isFromObscuredWindow(),
        )
    }

    private fun protectedButton(): Button {
        val activity = activities.track(Robolectric.buildActivity(Activity::class.java)).setup().get()
        val btn = Button(activity)
        btn.isClickable = true
        btn.isFocusable = true
        btn.refuseObscuredTouches()
        assertTrue(btn.filterTouchesWhenObscured)
        val root = FrameLayout(activity)
        root.addView(btn, FrameLayout.LayoutParams(200, 200))
        activity.setContentView(root)
        return btn
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ObscuredTouchesPre29Test {

    @Test
    fun `API 28 does not treat the partial flag as a drop`() {
        assertFalse(
            event(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                .isFromObscuredWindow(),
        )
        assertTrue(
            event(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
                .isFromObscuredWindow(),
        )
    }
}

internal fun event(
    action: Int,
    flags: Int,
    x: Float = 10f,
    y: Float = 10f,
    downTime: Long = SystemClock.uptimeMillis(),
    eventTime: Long = downTime,
): MotionEvent {
    val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0 })
    val coords = arrayOf(MotionEvent.PointerCoords().apply {
        this.x = x
        this.y = y
    })
    return MotionEvent.obtain(
        downTime,
        eventTime,
        action,
        1,
        props,
        coords,
        0,
        0,
        1f,
        1f,
        0,
        0,
        InputDevice.SOURCE_TOUCHSCREEN,
        flags,
    )
}

internal fun tap(view: View, flags: Int) {
    val downTime = SystemClock.uptimeMillis()
    val down = event(MotionEvent.ACTION_DOWN, flags, downTime = downTime, eventTime = downTime)
    val up = event(MotionEvent.ACTION_UP, flags, downTime = downTime, eventTime = downTime + 50)
    view.dispatchTouchEvent(down)
    view.dispatchTouchEvent(up)
    shadowOf(Looper.getMainLooper()).idle()
    down.recycle()
    up.recycle()
}
