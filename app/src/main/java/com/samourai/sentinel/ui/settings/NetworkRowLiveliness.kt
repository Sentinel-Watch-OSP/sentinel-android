package com.samourai.sentinel.ui.settings

/**
 * Shared Network-page liveliness. A last confirmed connection stays
 * on its last-known-good (green) state for [GRACE_MS] while a
 * re-check runs. The window is measured from when the current check
 * or gap started, not from the age of the last success, so a
 * confirmation from earlier in the process does not flash amber
 * the moment it is older than 60s. Hard failures do not use this
 * window. There is no checking cue, spinner, or timer during the
 * window: the row just shows the last good state.
 *
 * With no prior good state, the row stays on a quiet "Not checked
 * yet" until a result arrives or the window lapses. Amber or red
 * appears only after 60s with no confirmation, or at once on a
 * hard failure.
 */
internal object NetworkRowLiveliness {
    const val GRACE_MS = 60_000L

    const val NOT_CHECKED = "Not checked yet"
    const val CHECKING = "Checking\u2026"
    const val COULD_NOT_CONFIRM = "Could not confirm"

    enum class Tone {
        GREEN,
        QUIET,
        AMBER,
        RED,
    }

    enum class Phase {
        LAST_GOOD,
        UNCHECKED,
        RETRYING,
        GRACE_EXCEEDED,
        HARD_FAILURE,
    }

    data class Decision(
        val phase: Phase,
        val tone: Tone,
        val showRetry: Boolean,
    )

    /**
     * True when [timestamp] is in `[0, graceMs]` of [now]. A null
     * or future timestamp is outside the window.
     */
    fun withinGrace(
        timestamp: Long?,
        now: Long,
        graceMs: Long = GRACE_MS,
    ): Boolean {
        if (timestamp == null) return false
        val age = now - timestamp
        return age in 0L..graceMs
    }

    /**
     * Keep the last-known-good state while no re-check or gap is
     * running, or while the current check or gap is still inside
     * [graceMs]. A null [checkingSinceMillis] is only the idle
     * case after a success while still ready. A not-ready gap or
     * a re-check must start a clock; otherwise the 60s bound
     * never ends. The confirmation's own age is not what ends
     * the window.
     */
    fun holdLastGood(
        confirmedAtMillis: Long?,
        checkingSinceMillis: Long?,
        now: Long,
        graceMs: Long = GRACE_MS,
    ): Boolean {
        if (confirmedAtMillis == null) return false
        if (checkingSinceMillis == null) return true
        return withinGrace(checkingSinceMillis, now, graceMs)
    }

    enum class RetryReason {
        NONE,
        GRACE_EXCEEDED,
        HARD_FAILURE,
    }

    fun showRetry(reason: RetryReason): Boolean = reason != RetryReason.NONE

    fun retryReason(
        hardFailure: Boolean,
        confirmedAtMillis: Long?,
        now: Long,
        checkingSinceMillis: Long? = null,
        retrying: Boolean = false,
        graceMs: Long = GRACE_MS,
    ): RetryReason {
        val decision = decide(
            hardFailure = hardFailure,
            confirmedAtMillis = confirmedAtMillis,
            checkingSinceMillis = checkingSinceMillis,
            now = now,
            retrying = retrying,
            graceMs = graceMs,
        )
        return when (decision.phase) {
            Phase.HARD_FAILURE -> RetryReason.HARD_FAILURE
            Phase.GRACE_EXCEEDED -> RetryReason.GRACE_EXCEEDED
            else -> RetryReason.NONE
        }
    }

    fun decide(
        hardFailure: Boolean,
        confirmedAtMillis: Long?,
        checkingSinceMillis: Long?,
        now: Long,
        retrying: Boolean = false,
        graceMs: Long = GRACE_MS,
    ): Decision {
        if (hardFailure && !retrying) {
            return Decision(Phase.HARD_FAILURE, Tone.AMBER, showRetry = true)
        }
        if (retrying) {
            if (checkingSinceMillis != null && !withinGrace(checkingSinceMillis, now, graceMs)) {
                return Decision(Phase.GRACE_EXCEEDED, Tone.AMBER, showRetry = true)
            }
            return Decision(Phase.RETRYING, Tone.QUIET, showRetry = false)
        }
        if (holdLastGood(confirmedAtMillis, checkingSinceMillis, now, graceMs)) {
            return Decision(Phase.LAST_GOOD, Tone.GREEN, showRetry = false)
        }
        if (checkingSinceMillis == null || withinGrace(checkingSinceMillis, now, graceMs)) {
            return Decision(Phase.UNCHECKED, Tone.QUIET, showRetry = false)
        }
        return Decision(Phase.GRACE_EXCEEDED, Tone.AMBER, showRetry = true)
    }
}
