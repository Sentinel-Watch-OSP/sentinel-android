package com.samourai.sentinel.ui.whatsnew

/**
 * #772: when the What's new popup may appear.
 *
 * Package install times tell a fresh install from an update, and they
 * live in the package manager, so a process death cannot turn one into
 * the other. The popup itself is allowed only on an unlocked Home
 * screen. The Tasks disguise, the lock screen, and migration never
 * reach [WhatsNewAction.SHOW], so they never inflate the logo.
 */
internal enum class InstallKind {
    /** firstInstallTime and lastUpdateTime are the same. Never show. */
    FRESH,
    /** lastUpdateTime is later. Show only when this version has notes. */
    UPGRADE,
    /** Times missing or contradictory. Decide again later. Write nothing. */
    UNKNOWN,
}

/**
 * Where the call is coming from. Only [HOME] may show the popup, and
 * only after the session is unlocked. [DISGUISE] is the Tasks list.
 */
internal enum class WhatsNewSurface {
    HOME,
    DISGUISE,
    LOCK,
    MIGRATION,
    OTHER,
}

internal enum class WhatsNewAction {
    /** Build the dialog. The version is stored when the person dismisses it. */
    SHOW,
    /** Nothing to show. Store this version so a later launch does not ask again. */
    REMEMBER,
    /** A lock, the disguise, migration, or another dialog is in front. Try later. */
    HOLD,
    /** This version was already stored. */
    DONE,
}

internal data class WhatsNewRequest(
    val installedVersion: String,
    val seenVersion: String?,
    val installKind: InstallKind,
    val hasNotes: Boolean,
    val surface: WhatsNewSurface,
    val sessionUnlocked: Boolean,
    val blockingDialog: Boolean,
)

/**
 * versionName as shipped: MAJOR.MINOR.PATCH with an optional suffix.
 * A key, a payment code, or a free-form id does not match.
 */
internal val VERSION_TOKEN = Regex("^[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}[0-9A-Za-z.\\-]{0,48}$")

internal fun versionTokenOk(version: String): Boolean = VERSION_TOKEN.matches(version)

internal fun normalizeVersion(raw: String): String = raw.trim().removePrefix("v")

/**
 * Equal times are a fresh install (PackageManager writes both at once).
 * A later lastUpdateTime is an update. Anything else is left undecided
 * so we do not store a guess that would hide the notes forever.
 */
internal fun installKind(firstInstallTimeMillis: Long, lastUpdateTimeMillis: Long): InstallKind =
    when {
        firstInstallTimeMillis <= 0L || lastUpdateTimeMillis <= 0L -> InstallKind.UNKNOWN
        lastUpdateTimeMillis > firstInstallTimeMillis -> InstallKind.UPGRADE
        lastUpdateTimeMillis == firstInstallTimeMillis -> InstallKind.FRESH
        else -> InstallKind.UNKNOWN
    }

internal fun decide(request: WhatsNewRequest): WhatsNewAction {
    val installed = normalizeVersion(request.installedVersion)
    if (!versionTokenOk(installed)) return WhatsNewAction.HOLD
    val seen = request.seenVersion?.let { normalizeVersion(it) }
    if (seen == installed) return WhatsNewAction.DONE
    if (request.installKind == InstallKind.FRESH) return WhatsNewAction.REMEMBER
    if (request.installKind == InstallKind.UNKNOWN) return WhatsNewAction.HOLD
    if (!request.hasNotes) return WhatsNewAction.REMEMBER
    val onUnlockedHome = request.sessionUnlocked &&
        request.surface == WhatsNewSurface.HOME &&
        !request.blockingDialog
    return if (onUnlockedHome) WhatsNewAction.SHOW else WhatsNewAction.HOLD
}

/**
 * Before onboarding or startup writes any data. Clearing app data removes
 * the stored version and all app data, but Android keeps the package's
 * install and update times, so those times alone cannot identify a reset.
 * An upgrade from an older version may have no stored version either;
 * its existing app data distinguishes it, and its notes stay pending.
 */
internal fun recordAtFirstRun(
    installedVersion: String,
    seenVersion: String?,
    installKind: InstallKind,
    hasAppData: Boolean,
): Boolean {
    if (seenVersion != null) return false
    if (!versionTokenOk(normalizeVersion(installedVersion))) return false
    return installKind == InstallKind.FRESH || !hasAppData
}

/**
 * Public release page for this version. Display text only: the app does
 * not open it and does not request it.
 */
internal fun releaseNotesAddress(version: String): String {
    val normalized = normalizeVersion(version)
    // A stable release (MAJOR.MINOR.PATCH, no suffix) is published on the
    // organization repository. Pre-releases with a suffix stay on the fork.
    val repository = if (STABLE_VERSION.matches(normalized)) {
        "Sentinel-Watch-OSP/sentinel-android"
    } else {
        "tetragrammalol/sentinel-android-dojobay"
    }
    return "https://github.com/$repository/releases/tag/v$normalized"
}

private val STABLE_VERSION = Regex("^[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}$")
