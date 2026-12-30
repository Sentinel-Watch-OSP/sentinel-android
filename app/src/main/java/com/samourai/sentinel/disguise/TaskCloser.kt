package com.samourai.sentinel.disguise

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import timber.log.Timber

/**
 * Closes Sentinel: every activity of its task, and the task itself in
 * Recents.
 *
 * `finishAndRemoveTask()` from an activity that isn't the task root only
 * finishes that one activity, so the user lands back on the screen below
 * it. Asking the task for its own removal (`AppTask`) takes the whole task.
 * `finishAffinity()` then covers the case where that call isn't available.
 * Neither stops Tor or ends the process.
 */
object TaskCloser {

    fun closeWholeTask(
        activity: Activity,
        removeAppTasks: (Context) -> Unit = ::removeAppTasks,
    ) {
        try {
            removeAppTasks(activity)
        } catch (e: RuntimeException) {
            Timber.w(e, "Close Sentinel: couldn't remove the app's tasks")
        }
        activity.finishAffinity()
        activity.finishAndRemoveTask()
    }

    /** Removes each task the app has, including a Tasks one left behind. */
    fun removeAppTasks(context: Context) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        manager.appTasks.forEach { it.finishAndRemoveTask() }
    }
}
