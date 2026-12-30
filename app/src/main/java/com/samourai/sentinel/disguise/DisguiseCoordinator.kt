package com.samourai.sentinel.disguise

import android.content.Context
import androidx.annotation.WorkerThread
import com.samourai.sentinel.disguise.DisguiseController.Result
import com.samourai.sentinel.ui.tasks.TaskStore
import com.samourai.sentinel.ui.tasks.TasksActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.PaymentNotifications

/**
 * What Settings and Erase do around the launcher switch: the stored
 * Hide as Tasks setting, payment notifications and the to-do list.
 * Everything here blocks, so call it off the main thread.
 */
class DisguiseCoordinator(
    private val controller: DisguiseController,
    private val prefs: PrefsUtil,
    private val tasks: TaskStore,
    private val clearPaymentNotifications: () -> Unit,
    /** Waits for edits the Tasks screen has queued, so a delete is not undone by a late save. */
    private val drainTaskWrites: () -> Unit = { TasksActivity.awaitWrites() },
) {

    /** True when Hide as Tasks is on or the to-do list has items: Erase warns that the list goes too. */
    fun eraseWarningNeeded(): Boolean = prefs.hideAsTasks == true || tasks.hasItems()

    /**
     * Turns Hide as Tasks on or off. The setting is stored first, so a
     * crash mid-switch is finished by the startup repair. If the switch
     * fails the setting goes back and the launcher is as it was. Hiding
     * also clears the payment notifications already showing.
     */
    @WorkerThread
    fun setHidden(hidden: Boolean): Result {
        val previous = prefs.hideAsTasks == true
        prefs.hideAsTasks = hidden
        val result = controller.setHidden(hidden)
        if (result == Result.FAILED) {
            prefs.hideAsTasks = previous
            return result
        }
        if (hidden) clearPaymentNotifications()
        return result
    }

    /**
     * Before the Erase wipe: puts the Sentinel icon back, then deletes the
     * to-do list and the payment notifications (the ones showing and the
     * ids recorded for them, which live in their own preferences file).
     * The order matters: a wipe that leaves the Tasks icon
     * would hide an empty install. When the switch fails this returns
     * false and has touched neither the setting nor the list, and the
     * caller must not wipe.
     */
    @WorkerThread
    fun restoreForErase(): Boolean {
        if (controller.setHidden(false) == Result.FAILED) return false
        prefs.hideAsTasks = false
        drainTaskWrites()
        tasks.delete()
        clearPaymentNotifications()
        return true
    }

    companion object {
        fun forApp(context: Context, prefs: PrefsUtil): DisguiseCoordinator {
            val app = context.applicationContext
            return DisguiseCoordinator(
                DisguiseController.forApp(app),
                prefs,
                TaskStore.forApp(app),
                { PaymentNotifications.clearPosted(app) },
            )
        }
    }
}
