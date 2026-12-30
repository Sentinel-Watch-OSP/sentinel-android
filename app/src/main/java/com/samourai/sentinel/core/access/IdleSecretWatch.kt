package com.samourai.sentinel.core.access

import com.samourai.sentinel.ui.dojo.concealDojoMemory
import com.samourai.sentinel.ui.views.PinHandoff
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #787. The 15 minute idle window has to drop the payload key even when
 * no activity resumes and nothing is touched: the app is backgrounded,
 * the screen is off, or a split-screen session sits idle.
 *
 * [arm] reads the idle clock and runs [lockNow] when that delay elapses.
 * [AccessFactory.updatePin] arms it again, so a real touch or unlock
 * restarts the window.
 */
internal object IdleSecretWatch {

    fun interface Cancel {
        fun cancel()
    }

    /** False until the process has come to the foreground. */
    @Volatile
    var inForeground: Boolean = false

    var pinConfigured: () -> Boolean = { false }

    /** Shows the lock screen when a resumed activity is still in front. */
    var onLocked: () -> Unit = {}

    private var schedule: ((Long, () -> Unit) -> Cancel)? = null
    private var pending: Cancel? = null
    private val timerLock = Any()
    private val locking = AtomicBoolean(false)

    fun setScheduler(scheduler: (Long, () -> Unit) -> Cancel) {
        schedule = scheduler
    }

    fun clearForTest() {
        synchronized(timerLock) {
            pending?.cancel()
            pending = null
        }
        schedule = null
        pinConfigured = { false }
        onLocked = {}
        inForeground = false
        locking.set(false)
    }

    fun arm() {
        synchronized(timerLock) {
            pending?.cancel()
            pending = null
        }
        val access = AccessFactory.getInstance(null)
        if (!pinConfigured() || !access.isSessionAdmitted) return
        val remain = access.millisUntilTimeout()
        if (remain <= 0L) {
            lockNow()
            return
        }
        val scheduler = schedule ?: return
        val handle = scheduler(remain) {
            val again = AccessFactory.getInstance(null)
            if (pinConfigured() && again.isSessionAdmitted && again.isTimedOut) {
                lockNow()
            }
        }
        synchronized(timerLock) {
            pending?.cancel()
            pending = handle
        }
    }

    /** ProcessLifecycleOwner ON_STOP. The key is cleared with no resume. */
    fun onBackground() {
        inForeground = false
        arm()
    }

    /** Screen turned off. The activity may never resume. */
    fun onScreenOff() {
        arm()
    }

    /** Split-screen (or any resumed screen) with no further touch. */
    fun onSplitScreenIdle() {
        inForeground = true
        arm()
    }

    /** ProcessLifecycleOwner ON_START. A window that already expired locks. */
    fun onForeground() {
        inForeground = true
        val access = AccessFactory.getInstance(null)
        if (pinConfigured() && access.isSessionAdmitted && access.isTimedOut) {
            lockNow()
        } else {
            arm()
        }
    }

    fun cancelPending() {
        synchronized(timerLock) {
            pending?.cancel()
            pending = null
        }
    }

    private fun lockNow() {
        if (!locking.compareAndSet(false, true)) return
        try {
            synchronized(timerLock) {
                pending?.cancel()
                pending = null
            }
            lockIdleSecrets(AccessFactory.getInstance(null))
            if (inForeground) {
                onLocked()
            }
        } finally {
            locking.set(false)
        }
    }
}

/**
 * Pause payload work and wipe the key that was current when this lock
 * started. A key installed by a later unlock has a newer generation and
 * is left in place.
 */
internal fun lockIdleSecrets(access: AccessFactory) {
    val expected = access.secretGeneration()
    access.payloadSession.lock {
        if (access.clearSecretsIfGeneration(expected)) {
            // A PIN offered for unlock and not yet taken is still in memory.
            PinHandoff.clear()
            concealDojoMemory()
        }
    }
}
