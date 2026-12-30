package com.samourai.sentinel.ui.views

import android.os.Build
import android.view.Window
import com.samourai.sentinel.R

/**
 * #565: untrusted overlays cannot draw over this window on API 31+.
 * Requires `android.permission.HIDE_OVERLAY_WINDOWS`, a normal
 * permission declared in the manifest and granted at install.
 *
 * [Window.setHideOverlayWindows] throws [SecurityException] when
 * [android.content.Context.checkSelfPermission] has not granted that
 * permission to this process. Robolectric keeps that grant map empty
 * even when the manifest declares the permission, so the call is
 * wrapped in try/catch: a confirm sheet or PIN pad still opens, and
 * a mistaken DENIED cannot skip a grant the system would have allowed.
 * The buttons still refuse obscured taps via [refuseObscuredTouches].
 */
internal fun Window.hideUntrustedOverlays() {
    if (Build.VERSION.SDK_INT < 31) return
    try {
        setHideOverlayWindows(true)
    } catch (_: SecurityException) {
        // See KDoc: Robolectric, or an unexpected missing grant.
    }
}

internal fun Window.showUntrustedOverlays() {
    if (Build.VERSION.SDK_INT < 31) return
    try {
        setHideOverlayWindows(false)
    } catch (_: SecurityException) {
        // Same grant gap as [hideUntrustedOverlays].
    }
}

/**
 * #565: the PIN pad and some money-path Activities share a host
 * window. Each surface acquires while it is showing and releases
 * when it leaves, so dismissing a pad does not clear hide-overlays
 * out from under Import / Broadcast / Send.
 */
@Suppress("UNCHECKED_CAST")
private fun Window.hideOverlayOwners(): MutableSet<Any> {
    val existing = decorView.getTag(R.id.hide_untrusted_overlay_owners) as? MutableSet<Any>
    if (existing != null) return existing
    val created = mutableSetOf<Any>()
    decorView.setTag(R.id.hide_untrusted_overlay_owners, created)
    return created
}

internal fun Window.acquireHideUntrustedOverlays(owner: Any) {
    hideOverlayOwners().add(owner)
    hideUntrustedOverlays()
}

internal fun Window.releaseHideUntrustedOverlays(owner: Any) {
    val owners = hideOverlayOwners()
    owners.remove(owner)
    if (owners.isEmpty()) {
        showUntrustedOverlays()
    }
}
