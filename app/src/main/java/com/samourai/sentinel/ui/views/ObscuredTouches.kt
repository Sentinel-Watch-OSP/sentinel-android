package com.samourai.sentinel.ui.views

import android.os.Build
import android.view.MotionEvent
import android.view.View

/**
 * #565: a touch arrived through a window that is fully covered, or
 * (API 29+) only partly covered. [View.filterTouchesWhenObscured]
 * looks only at [MotionEvent.FLAG_WINDOW_IS_OBSCURED], which is the
 * documented official gap (MASTG-BEST-0040).
 */
internal fun MotionEvent.isFromObscuredWindow(): Boolean {
    if (flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0) return true
    if (Build.VERSION.SDK_INT >= 29 &&
        flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0
    ) {
        return true
    }
    return false
}

/**
 * #565: drop fully obscured taps and, on API 29+, partially
 * obscured taps. Sets [View.filterTouchesWhenObscured] for the
 * official full-obscure path and consumes a partial-obscure touch
 * so it never becomes a click.
 */
internal fun View.refuseObscuredTouches() {
    filterTouchesWhenObscured = true
    setOnTouchListener { _, event -> event.isFromObscuredWindow() }
}

/** Java call sites (the PIN keypad) use the same helper. */
object ObscuredTouches {
    @JvmStatic
    fun refuse(view: View) {
        view.refuseObscuredTouches()
    }
}
