package com.samourai.sentinel.ui.whatsnew

import android.content.Context

/**
 * #772: the only thing stored is the versionName whose notes were
 * dismissed, or that had nothing to show. It is its own preferences
 * file, not the wallet prefs, so a backup export and an erase do not
 * carry it and cannot put a key or an account id here.
 *
 * The write is [commit], not apply(). apply() can still be queued
 * when the process is killed in the moment after Got it, and the
 * next open would show the popup again. The value is one version
 * string, so the blocking write is what makes a dismissal survive
 * that process death.
 */
internal class WhatsNewStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun seenVersion(): String? =
        prefs.getString(KEY_SEEN_VERSION, null)?.takeIf { versionTokenOk(it) }

    /** False when [version] is not a version token, or the write did not land. */
    fun remember(version: String): Boolean {
        val normalized = normalizeVersion(version)
        if (!versionTokenOk(normalized)) return false
        return prefs.edit().putString(KEY_SEEN_VERSION, normalized).commit()
    }

    companion object {
        const val PREFS_NAME = "whats_new_notice"
        const val KEY_SEEN_VERSION = "seen_version"
    }
}
