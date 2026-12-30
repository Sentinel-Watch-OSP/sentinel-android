package com.samourai.sentinel.disguise

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.WorkerThread

/**
 * Owns the two launcher entries: the `.ui.MainActivity` alias (Sentinel
 * icon, enabled in the manifest) and the `StealthLauncher` alias (Tasks
 * icon, disabled in the manifest).
 *
 * Rules:
 * - A component that was never changed reports the default state, which
 *   means its manifest value.
 * - Nothing is written when an entry already has the wanted state, so a
 *   user who never hides causes no writes at all.
 * - The destination entry is enabled and read back before the other one
 *   is disabled. If the read-back fails, nothing is disabled. There is
 *   never a moment with no launcher entry.
 * - If the other entry can't be disabled, the destination goes back to
 *   its previous state before FAILED is reported, so a failed switch
 *   doesn't leave both icons showing.
 *
 * Blocking: on API 30+ writes are synchronous to disk, so call from a
 * background thread.
 */
class DisguiseController(
    private val states: ComponentStates,
    private val mainEntry: ComponentName,
    private val stealthEntry: ComponentName,
) {

    enum class Result {
        /** Both entries already matched; nothing was written. */
        UNCHANGED,
        /** At least one entry was written and the end state matches. */
        SWITCHED,
        /** The switch didn't complete; both entries are back as they were. */
        FAILED,
    }

    /** Read/write seam over [PackageManager] so the order can be tested. */
    interface ComponentStates {
        fun get(component: ComponentName): Int
        fun set(component: ComponentName, newState: Int)
    }

    fun isMainEnabled(): Boolean = isEnabled(mainEntry, defaultEnabled = true)

    fun isStealthEnabled(): Boolean = isEnabled(stealthEntry, defaultEnabled = false)

    /** True when the Tasks icon is the launcher entry and the Sentinel one is off. */
    fun isHidden(): Boolean = isStealthEnabled() && !isMainEnabled()

    /**
     * Moves the launcher to the Tasks icon ([hidden] true) or back to the
     * Sentinel icon. Enable first, read back, then disable.
     */
    @WorkerThread
    fun setHidden(hidden: Boolean): Result {
        val (destination, destinationDefault) =
            if (hidden) stealthEntry to false else mainEntry to true
        val (other, otherDefault) =
            if (hidden) mainEntry to true else stealthEntry to false
        var wrote = false
        // The destination's state before this call, once it has been
        // written, so a failure further on can put it back.
        var destinationBefore: Int? = null
        try {
            if (!isEnabled(destination, destinationDefault)) {
                val before = states.get(destination)
                states.set(destination, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
                destinationBefore = before
                wrote = true
                // The write didn't take, so there is nothing to put back.
                if (!isEnabled(destination, destinationDefault)) return Result.FAILED
            }
            if (isEnabled(other, otherDefault)) {
                states.set(other, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                wrote = true
                if (isEnabled(other, otherDefault)) {
                    destinationBefore?.let { rollBack(destination, it) }
                    return Result.FAILED
                }
            }
        } catch (e: RuntimeException) {
            // SecurityException or IllegalArgumentException from the
            // package manager. A destination enabled by this call is put
            // back, so the launcher is left with the entry it had.
            destinationBefore?.let { rollBack(destination, it) }
            return Result.FAILED
        }
        return if (wrote) Result.SWITCHED else Result.UNCHANGED
    }

    /**
     * Best effort: puts [component] back to [state]. A failure here is
     * swallowed, so the caller still reports the original FAILED; the
     * startup repair tries again on the next process start.
     */
    private fun rollBack(component: ComponentName, state: Int) {
        try {
            states.set(component, state)
        } catch (e: RuntimeException) {
            // Nothing more to do here.
        }
    }

    /**
     * Startup repair: brings the entries in line with the stored Hide as
     * Tasks setting. Covers a write lost to power loss before API 30, a
     * crash mid-switch and cleared app data. Writes nothing when they
     * already agree.
     */
    @WorkerThread
    fun repair(storedHidden: Boolean): Result = setHidden(storedHidden)

    private fun isEnabled(component: ComponentName, defaultEnabled: Boolean): Boolean =
        when (states.get(component)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> defaultEnabled
            else -> false
        }

    /** The real [PackageManager]. Always DONT_KILL_APP; SYNCHRONOUS from API 30. */
    class PackageManagerStates(
        private val packageManager: PackageManager,
        private val sdkInt: Int = Build.VERSION.SDK_INT,
    ) : ComponentStates {
        override fun get(component: ComponentName): Int =
            packageManager.getComponentEnabledSetting(component)

        override fun set(component: ComponentName, newState: Int) {
            packageManager.setComponentEnabledSetting(component, newState, writeFlags(sdkInt))
        }
    }

    companion object {
        const val MAIN_ENTRY = "com.samourai.sentinel.ui.MainActivity"
        const val STEALTH_ENTRY = "com.samourai.sentinel.StealthLauncher"

        /** SYNCHRONOUS (API 30) writes the state to disk before returning. */
        fun writeFlags(sdkInt: Int): Int {
            var flags = PackageManager.DONT_KILL_APP
            if (sdkInt >= Build.VERSION_CODES.R) {
                flags = flags or PackageManager.SYNCHRONOUS
            }
            return flags
        }

        /**
         * Component class names don't change with the staging flavor's
         * application ID; only the package does.
         */
        fun forApp(context: Context): DisguiseController {
            val app = context.applicationContext
            return DisguiseController(
                PackageManagerStates(app.packageManager),
                ComponentName(app.packageName, MAIN_ENTRY),
                ComponentName(app.packageName, STEALTH_ENTRY),
            )
        }
    }
}
