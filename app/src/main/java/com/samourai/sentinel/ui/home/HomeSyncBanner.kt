package com.samourai.sentinel.ui.home

import android.transition.ChangeBounds
import android.view.View
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.samourai.sentinel.core.SyncState

/**
 * The bottom-left circle on the home sync banner.
 *
 * [Spinning] is the indeterminate indicator. [Hidden] is the idle,
 * success, and failed treatments (the circle is not on screen).
 */
internal enum class BannerSpinner {
    Spinning,
    Hidden,
}

/**
 * #820: Tor boot keeps the circle spinning at every bootstrap percent.
 *
 * A determinate arc does not spin. The first percent in 1..99 used to
 * switch this circle into that arc, and later percents never moved it:
 * kmp-tor reports the climb as ON, and the banner only sampled progress
 * while the daemon was still STARTING (always 0) or from one collections
 * emission. The percent stays in [torBootBannerText].
 */
internal fun bannerSpinner(state: SyncState): BannerSpinner = when (state) {
    is SyncState.WaitingForTor, is SyncState.Syncing -> BannerSpinner.Spinning
    is SyncState.Idle, is SyncState.Success, is SyncState.Failed -> BannerSpinner.Hidden
}

/** Banner label while Tor is climbing. Percent only once it is real. */
internal fun torBootBannerText(progress: Int): String =
    if (progress in 1..99) "Connecting via Tor\u2026 $progress%"
    else "Connecting via Tor\u2026"

/**
 * Next percent to write onto a banner that is already waiting for Tor.
 *
 * Null means leave the banner alone: not waiting, already showing this
 * percent, or the climb has finished (100). Callers must not treat a
 * null as "Tor is ready"; readiness is still boot=100 plus the SOCKS
 * listener. Same percent is skipped so a repeated ON emission does not
 * re-render the circle and restart its animator.
 */
internal fun bootstrapBannerProgress(current: SyncState?, reported: Int): Int? {
    if (current !is SyncState.WaitingForTor) return null
    if (reported !in 0..99) return null
    if (current.progress == reported) return null
    return reported
}

/**
 * Writes the next climb percent, or nothing.
 *
 * The caller supplies [write]. Home uses `syncState.value =` on the
 * main thread so the next ON tick reads this percent. A queued
 * postValue can still be sitting when that tick runs, and LiveData
 * keeps only the latest queued value, so the label lands a tick late.
 * [write] is not called when the banner is not already waiting, when
 * the percent is unchanged, or when the climb has finished (100).
 * That keeps the banner from opening here and from looking ready.
 */
internal fun publishBootstrapLabel(
    current: SyncState?,
    reported: Int,
    write: (SyncState.WaitingForTor) -> Unit,
) {
    val next = bootstrapBannerProgress(current, reported) ?: return
    write(SyncState.WaitingForTor(next))
}

/**
 * Circle for one sync state. Returns whether the view was written.
 * A second spinning state does not touch a circle that is already
 * indeterminate and visible, so a progress tick does not restart the
 * animator. The return is for tests; callers may ignore it.
 */
internal fun applyHomeBannerSpinner(state: SyncState, indicator: CircularProgressIndicator): Boolean =
    when (bannerSpinner(state)) {
        BannerSpinner.Spinning -> showHomeBannerSpinner(indicator)
        BannerSpinner.Hidden -> hideHomeBannerSpinner(indicator)
    }

/**
 * Indeterminate circle. A mode switch runs while the view is
 * INVISIBLE: Material 1.4 throws if a visible indicator is switched
 * to indeterminate. Returns whether visibility or the mode was written.
 */
internal fun showHomeBannerSpinner(indicator: CircularProgressIndicator): Boolean {
    var wrote = false
    if (!indicator.isIndeterminate) {
        indicator.visibility = View.INVISIBLE
        indicator.isIndeterminate = true
        wrote = true
    }
    if (indicator.visibility != View.VISIBLE) {
        indicator.visibility = View.VISIBLE
        wrote = true
    }
    return wrote
}

/**
 * Gone, and indeterminate again, so the next climb starts spinning.
 * Returns whether visibility or the mode was written.
 */
internal fun hideHomeBannerSpinner(indicator: CircularProgressIndicator): Boolean {
    var wrote = false
    if (indicator.visibility != View.GONE) {
        indicator.visibility = View.GONE
        wrote = true
    }
    if (!indicator.isIndeterminate) {
        indicator.isIndeterminate = true
        wrote = true
    }
    return wrote
}

/**
 * Glide for the New button when the banner shows or hides. The circle
 * is excluded so the layout animation does not pause its drawable.
 */
internal fun homeBannerGlide(circle: View): ChangeBounds =
    ChangeBounds().apply {
        duration = 250L
        excludeTarget(circle, true)
    }
