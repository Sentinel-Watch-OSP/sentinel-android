package com.samourai.sentinel.ui.settings

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.R
import timber.log.Timber

/**
 * Where the Dojo row's status line sits. It stays right under the
 * "Dojo Full Node" title, beside Details and Disable, the way the Tor
 * row reads. #720 shortened the burst's progress and residue so they
 * fit in that title column; wide placement would drop the status under
 * the two-line "Change / Disable" button and leave a blank gap under
 * the title. placeStatus(wide = true) remains for the layout helper
 * itself, but the Network screen no longer uses it for burst labels.
 */
internal object DojoRowLayout {

    /**
     * Main thread only. Off it, removeView succeeds and addView then
     * throws, which would leave the Dojo status detached and silently gone
     * from the screen. So nothing is touched off the main thread: a debug
     * build fails loudly ([strict]); a release build logs it and makes the
     * move on the main thread instead.
     */
    fun placeStatus(row: View, wide: Boolean, strict: Boolean = BuildConfig.DEBUG) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            check(!strict) { "DojoRowLayout.placeStatus called off the main thread" }
            Timber.e("DojoRowLayout.placeStatus called off the main thread; moved to the main thread")
            Handler(Looper.getMainLooper()).post { placeStatus(row, wide, strict) }
            return
        }
        val target = row.findViewById<ViewGroup>(
            if (wide) R.id.network_dojo_column else R.id.network_dojo_title_block
        ) ?: return
        // Status and "Tap to retry" travel together so the retry
        // line stays under the status in both placements.
        val moving = listOf(
            row.findViewById<View>(R.id.network_dojo_status),
            row.findViewById<View>(R.id.network_dojo_detail),
        )
        if (moving[0] == null) return
        if (moving.all { it == null || it.parent === target }) return
        moving.forEach { view ->
            if (view == null) return@forEach
            (view.parent as? ViewGroup)?.removeView(view)
            // Both parents are vertical LinearLayouts, so each view keeps
            // its own LayoutParams.
            target.addView(view)
        }
    }
}
