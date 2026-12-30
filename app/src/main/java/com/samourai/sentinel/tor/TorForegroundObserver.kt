package com.samourai.sentinel.tor

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/**
 * #648: the single app-level foreground hook. Registered once on
 * ProcessLifecycleOwner from the Application, so no Activity repeats it.
 * ProcessLifecycleOwner already debounces quick app switches (no STOP/START
 * pair inside its 700 ms window), and [SentinelTorManager.onAppForegrounded]
 * ignores short trips on top of that.
 *
 * ON_START is dispatched before the resumed Activity's onResume, so the
 * liveness gate is already closed when a screen asks whether to probe.
 */
internal class TorForegroundObserver(
    private val torRequired: () -> Boolean,
    private val onForeground: (torRequired: Boolean, backgroundedMs: Long) -> Unit,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) : LifecycleEventObserver {

    private var stoppedAt: Long? = null

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_STOP -> stoppedAt = clock()
            Lifecycle.Event.ON_START -> {
                val gone = stoppedAt?.let { (clock() - it).coerceAtLeast(0L) } ?: 0L
                stoppedAt = null
                onForeground(torRequired(), gone)
            }
            else -> Unit
        }
    }
}
