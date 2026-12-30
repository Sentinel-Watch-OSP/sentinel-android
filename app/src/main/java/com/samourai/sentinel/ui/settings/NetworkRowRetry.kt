package com.samourai.sentinel.ui.settings

import android.view.View
import android.widget.TextView
import com.samourai.sentinel.R

/**
 * Shared "Tap to retry" affordance for the Network page rows. The
 * wording is [R.string.explorer_status_tap_to_retry]. The detail line
 * under the status is the visible label; [targets] (the status column
 * and detail) are the tap target, so Enable / Disable / Renew / Details
 * are not swallowed. Hidden unless [showRetry] is true.
 */
internal object NetworkRowRetry {

    fun bind(
        targets: List<View?>,
        detail: TextView?,
        showRetry: Boolean,
        contentDescription: String?,
        onRetry: () -> Unit,
    ) {
        val listener = if (showRetry) View.OnClickListener { onRetry() } else null
        targets.forEach { view ->
            if (view == null) return@forEach
            view.isClickable = showRetry
            view.isFocusable = showRetry
            view.setOnClickListener(listener)
            view.contentDescription = if (showRetry) contentDescription else null
        }
        if (detail == null) return
        if (showRetry) {
            detail.text = detail.context.getString(R.string.explorer_status_tap_to_retry)
            detail.visibility = View.VISIBLE
        }
    }

    fun bindCue(cue: View?, visible: Boolean) {
        cue?.visibility = if (visible) View.VISIBLE else View.GONE
    }
}
