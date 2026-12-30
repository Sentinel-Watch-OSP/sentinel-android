package com.samourai.sentinel.ui.tasks

/**
 * Counts taps on the Tasks title. [TAPS] taps match when the last one
 * lands within the window of the first one of the run. The count lives
 * in memory only and is never stored or logged.
 *
 * A tap that comes after the window has passed starts a new run from
 * that tap. A match, [reset] (the screen pausing) and a timeout all
 * clear the count.
 */
class LaunchGesture {

    private var firstTapAt = 0L
    private var count = 0

    /**
     * Records one tap at [now] (a monotonic clock, in milliseconds) with
     * the window that applies to it. Returns true on the matching tap.
     */
    fun onTap(now: Long, windowMillis: Long): Boolean {
        if (count > 0 && now - firstTapAt > windowMillis) {
            count = 0
        }
        if (count == 0) {
            firstTapAt = now
        }
        count++
        if (count >= TAPS) {
            reset()
            return true
        }
        return false
    }

    fun reset() {
        count = 0
        firstTapAt = 0L
    }

    companion object {
        const val TAPS = 5
        const val WINDOW_MILLIS = 3_000L

        /** Five double-taps through a screen reader or switch access take longer. */
        const val ASSISTED_WINDOW_MILLIS = 10_000L

        fun windowFor(assistedInput: Boolean): Long =
            if (assistedInput) ASSISTED_WINDOW_MILLIS else WINDOW_MILLIS
    }
}
