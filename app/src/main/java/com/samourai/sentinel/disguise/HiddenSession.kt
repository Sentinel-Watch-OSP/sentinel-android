package com.samourai.sentinel.disguise

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.tasks.TasksActivity

/**
 * Hide as Tasks, for one process: whether Tor may start yet.
 *
 * A process started while hidden is usually a tap on the Tasks icon, so
 * Tor does not start at launch. It starts the first time a Sentinel
 * screen is created in this process (the PIN pad on the hand-off, or any
 * other Sentinel screen), and only when Tor is turned on. A process
 * started while not hidden starts Tor at launch, as before.
 *
 * Main thread only.
 */
class HiddenStartup(
    hiddenAtStart: Boolean,
    private val torEnabled: () -> Boolean,
    private val startTor: () -> Unit,
) {
    /** True until a Sentinel screen opens in a process that started hidden. */
    var torDeferred: Boolean = hiddenAtStart
        private set

    /** Called once from Application.onCreate. */
    fun onProcessStart() {
        if (!torDeferred && torEnabled()) startTor()
    }

    /** A Sentinel screen was created. Starts Tor once if it was held back. */
    fun onSentinelEntered() {
        if (!torDeferred) return
        torDeferred = false
        if (torEnabled()) startTor()
    }
}

/**
 * Hide as Tasks, in Recents. While hidden, every Sentinel screen shows
 * as "Tasks" with the Tasks icon, and no thumbnail of it is kept:
 * FLAG_SECURE on all API levels, plus setRecentsScreenshotEnabled(false)
 * on API 33 and later. Nothing is changed while not hidden; switching
 * either way closes Sentinel's task, so the next screens start clean.
 */
object HiddenRecents {

    fun apply(
        activity: Activity,
        hidden: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
        recentsScreenshots: (Activity, Boolean) -> Unit = ::setRecentsScreenshots,
    ) {
        if (!hidden) return
        activity.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) recentsScreenshots(activity, false)
        activity.setTaskDescription(neutralTaskDescription(activity, sdkInt))
    }

    fun neutralTaskDescription(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): ActivityManager.TaskDescription {
        val label = context.getString(R.string.tasks_app_name)
        return when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> taskDescriptionTiramisu(context, label)
            sdkInt >= Build.VERSION_CODES.P -> taskDescriptionPie(context, label)
            else -> {
                val icon = iconBitmap(context)
                if (icon != null) ActivityManager.TaskDescription(label, icon)
                else ActivityManager.TaskDescription(label)
            }
        }
    }

    /**
     * The API level is chosen by sdkInt, which lint does not treat as the
     * device level, so each newer call also checks Build.VERSION.SDK_INT,
     * which lint does see. In the app sdkInt is Build.VERSION.SDK_INT, so
     * the extra check changes nothing there; only a caller that passes a
     * higher sdkInt than the device takes the older path.
     */
    private fun taskDescriptionTiramisu(context: Context, label: String): ActivityManager.TaskDescription {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ActivityManager.TaskDescription.Builder()
                .setLabel(label)
                .setIcon(R.drawable.ic_tasks_icon)
                .build()
        }
        return taskDescriptionPie(context, label)
    }

    @Suppress("DEPRECATION")
    private fun taskDescriptionPie(context: Context, label: String): ActivityManager.TaskDescription {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ActivityManager.TaskDescription(label, R.drawable.ic_tasks_icon)
        }
        val icon = iconBitmap(context)
        return if (icon != null) ActivityManager.TaskDescription(label, icon)
        else ActivityManager.TaskDescription(label)
    }

    /** Before API 28 the task icon has to be a bitmap. */
    private fun iconBitmap(context: Context): Bitmap? = try {
        val size = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.launcherLargeIconSize?.takeIf { it > 0 } ?: DEFAULT_ICON_PX
        ContextCompat.getDrawable(context, R.drawable.ic_tasks_icon)?.toBitmap(size, size)
    } catch (e: RuntimeException) {
        null
    }

    private fun setRecentsScreenshots(activity: Activity, enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.setRecentsScreenshotEnabled(enabled)
        }
    }

    private const val DEFAULT_ICON_PX = 192
}

/**
 * Registered by SentinelApplication. The Tasks screen is left alone: it
 * has its own label and icon, and opening it is not a Sentinel entry.
 */
class HiddenActivityCallbacks(
    private val isHidden: () -> Boolean,
    private val startup: HiddenStartup,
    private val applyRecents: (Activity, Boolean) -> Unit = { activity, hidden ->
        HiddenRecents.apply(activity, hidden)
    },
) : Application.ActivityLifecycleCallbacks {

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity is TasksActivity) return
        startup.onSentinelEntered()
        applyRecents(activity, isHidden())
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is TasksActivity) return
        applyRecents(activity, isHidden())
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
