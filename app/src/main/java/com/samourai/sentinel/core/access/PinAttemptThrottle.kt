package com.samourai.sentinel.core.access

import com.samourai.sentinel.ui.utils.PrefsUtil

/**
 * #791: storage for the wrong-PIN attempt counter.
 *
 * One string value, so the count and the lockout deadline are written
 * together and cannot disagree after a force-stop. Production uses
 * [PrefsPinAttemptStore] (durable, device-local); tests use
 * [MemoryPinAttemptStore].
 */
interface PinAttemptStore {
    var pinAttemptState: String
}

class PrefsPinAttemptStore(private val prefs: PrefsUtil) : PinAttemptStore {
    override var pinAttemptState: String
        get() = prefs.pinAttemptState ?: ""
        set(value) {
            prefs.pinAttemptState = value
        }
}

class MemoryPinAttemptStore(initial: String = "") : PinAttemptStore {
    override var pinAttemptState: String = initial
}

/**
 * #791: counts wrong PINs and imposes a growing wait.
 *
 * The first [FREE_ATTEMPTS] wrong PINs are free. From the next one the
 * wait is 5, 10, 20, 40, 80, 160 seconds, then [MAX_DELAY_MS].
 *
 * The wait is measured on the monotonic clock ([android.os.SystemClock.elapsedRealtime],
 * which counts milliseconds since boot and cannot be changed from Date and
 * time settings) and stored together with [android.provider.Settings.Global.BOOT_COUNT],
 * as `attempts:bootCount:lockedUntilElapsedMs`. Force-stop, process death
 * and restart keep the wait, and moving the wall clock forward or back has
 * no effect on it. After a reboot the monotonic clock starts again, so a
 * changed boot count (or a stored deadline further ahead than
 * [MAX_DELAY_MS], which a reboot or a damaged value can produce) re-anchors
 * an active wait to the full wait for the stored count. A reboot can
 * therefore restart a wait but never shorten or clear it.
 *
 * A value written by an earlier build (`attempts:wallClockDeadline`) is
 * read once: if that deadline is still ahead on the wall clock, the wait is
 * re-anchored to the full wait for the stored count on the monotonic clock.
 *
 * [now], [bootCount] and [wallNow] are injectable for tests. Production
 * uses the monotonic clock, the device boot count and wall-clock time.
 * Every read-modify-write runs under one process-wide lock, because each
 * caller builds its own [PinAttemptThrottle] over the same stored value.
 */
class PinAttemptThrottle(
    private val store: PinAttemptStore,
    private val now: () -> Long = { monotonicNowMs() },
    private val bootCount: () -> Int = { deviceBootCount() },
    private val wallNow: () -> Long = { System.currentTimeMillis() },
) {

    /** Remaining wait in milliseconds, 0 when an attempt may run now. */
    fun remainingLockoutMs(): Long = synchronized(LOCK) { remainingLocked() }

    fun isLocked(): Boolean = remainingLockoutMs() > 0L

    /**
     * Records one wrong PIN and returns the wait that now applies, 0 when
     * the attempt was still free. Does not run while already locked: the
     * vault refuses a locked attempt before calling this.
     */
    fun recordFailure(): Long = synchronized(LOCK) {
        val previous = attempts()
        // Saturate instead of wrapping to Int.MIN_VALUE, which would read
        // back as 0 and reset the count.
        val attempts = if (previous == Int.MAX_VALUE) Int.MAX_VALUE else previous + 1
        val delay = delayAfter(attempts)
        val until = if (delay > 0L) now() + delay else 0L
        store.pinAttemptState = encode(attempts, bootCount(), until)
        delay
    }

    /** A correct PIN (or a new PIN) clears both the count and the wait. */
    fun reset() = synchronized(LOCK) {
        if (store.pinAttemptState != CLEAR) {
            store.pinAttemptState = CLEAR
        }
    }

    private fun remainingLocked(): Long {
        val state = read() ?: return 0L
        if (state.until <= 0L) return 0L
        val elapsed = now()
        val boot = bootCount()

        if (state.legacy) {
            // Earlier two-field value: the deadline was a wall-clock time.
            val left = state.until - wallNow()
            val delay = delayAfter(state.attempts)
            if (left <= 0L || delay <= 0L) {
                store.pinAttemptState = encode(state.attempts, boot, 0L)
                return 0L
            }
            store.pinAttemptState = encode(state.attempts, boot, elapsed + delay)
            return delay
        }

        val bootChanged = state.boot != boot
        val tooFarAhead = state.until - elapsed > MAX_DELAY_MS
        if (bootChanged || tooFarAhead) {
            val delay = delayAfter(state.attempts)
            store.pinAttemptState = encode(state.attempts, boot, if (delay > 0L) elapsed + delay else 0L)
            return delay
        }
        val left = state.until - elapsed
        if (left <= 0L) return 0L
        return minOf(left, MAX_DELAY_MS)
    }

    private class State(val attempts: Int, val boot: Int, val until: Long, val legacy: Boolean)

    private fun read(): State? {
        val parts = store.pinAttemptState.split(':')
        val attempts = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: return null
        return when (parts.size) {
            2 -> State(attempts, 0, parts[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L, legacy = true)
            3 -> State(
                attempts,
                parts[1].toIntOrNull() ?: 0,
                parts[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                legacy = false,
            )
            else -> null
        }
    }

    private fun attempts(): Int = read()?.attempts ?: 0

    private fun encode(attempts: Int, boot: Int, until: Long): String = "$attempts:$boot:$until"

    companion object {
        const val FREE_ATTEMPTS = 3
        const val MAX_DELAY_MS = 300_000L
        private const val CLEAR = "0:0:0"

        /** Shared by every instance: they all read and write the same stored value. */
        private val LOCK = Any()

        @Volatile
        private var deviceContext: android.content.Context? = null

        @Volatile
        private var bootCountForTest: (() -> Int)? = null

        /** Test hook for the device boot count. Null restores the real one. */
        internal fun setBootCountForTest(provider: (() -> Int)?) {
            bootCountForTest = provider
        }

        /** Remembers the application context used to read the boot count. */
        internal fun attachContext(context: android.content.Context) {
            deviceContext = context.applicationContext ?: context
        }

        /** Monotonic milliseconds since boot. Falls back to wall time only off-device. */
        internal fun monotonicNowMs(): Long = try {
            android.os.SystemClock.elapsedRealtime()
        } catch (t: Throwable) {
            System.currentTimeMillis()
        }

        /**
         * Current boot count, or 0 when it cannot be read. When it stays 0
         * across a reboot, a stored deadline further ahead than
         * [MAX_DELAY_MS] still triggers the re-anchor.
         */
        internal fun deviceBootCount(): Int {
            bootCountForTest?.let { return it() }
            return try {
                val context = deviceContext ?: Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null) as? android.content.Context
                if (context == null) {
                    0
                } else {
                    deviceContext = context.applicationContext ?: context
                    android.provider.Settings.Global.getInt(
                        context.contentResolver,
                        android.provider.Settings.Global.BOOT_COUNT,
                        0,
                    )
                }
            } catch (t: Throwable) {
                0
            }
        }

        private val DELAYS_MS = longArrayOf(
            5_000L,
            10_000L,
            20_000L,
            40_000L,
            80_000L,
            160_000L,
            MAX_DELAY_MS,
        )

        /** Wait after [attempts] wrong PINs, in milliseconds. */
        fun delayAfter(attempts: Int): Long {
            if (attempts <= FREE_ATTEMPTS) return 0L
            val index = attempts - FREE_ATTEMPTS - 1
            return DELAYS_MS[minOf(index, DELAYS_MS.size - 1)]
        }
    }
}

/**
 * #791: the user-facing wait copy. Same words as `R.string.pin_throttled`;
 * the vault has no Context, so it builds the sentence here.
 */
internal fun pinThrottledMessage(seconds: Long): String =
    "Too many wrong attempts. Try again in $seconds s."
