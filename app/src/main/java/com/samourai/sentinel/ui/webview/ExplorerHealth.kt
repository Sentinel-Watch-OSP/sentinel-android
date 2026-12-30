package com.samourai.sentinel.ui.webview

/**
 * Network-row state for the block explorer, and the only transport
 * the health check is allowed to use.
 *
 * The check goes over Tor or not at all. There is no direct route:
 * a missing proxy or a Tor daemon that is not ready blocks the
 * request, even when the WebView Tor gate would still allow a direct
 * page load.
 */
enum class ExplorerProbeRoute {
    TOR,
    BLOCK,
}

fun explorerProbeRoute(torReady: Boolean, proxyAvailable: Boolean): ExplorerProbeRoute =
    if (torReady && proxyAvailable) ExplorerProbeRoute.TOR else ExplorerProbeRoute.BLOCK

enum class ExplorerProbeOutcome {
    PENDING,
    REACHABLE,
    UNREACHABLE,
    UNCONFIRMED,
}

/**
 * Last probe for one bound explorer. Held by [ExplorerRepository]
 * so a new Network screen can paint it before the next check.
 * A reachable result is kept as last-known-good while a new
 * check runs. The liveliness window is measured from when that
 * check started, not from the age of the last success, so an
 * older reachable result still paints green for up to
 * [FRESH_FOR_MS]. A timeout
 * ([ExplorerProbeOutcome.UNCONFIRMED]) stays fresh only for
 * [UNCONFIRMED_FRESH_FOR_MS], so a cold Tor circuit does not sit
 * on the row for the whole grace window. A different explorer, or
 * no result, is unknown: that is the amber check. A timeout is
 * amber. A definitive failure is red.
 */
object ExplorerProbeMemory {
    const val FRESH_FOR_MS = com.samourai.sentinel.ui.settings.NetworkRowLiveliness.GRACE_MS

    /**
     * A timeout is not proof the explorer is down. Long enough that
     * a burst of refreshes does not open a second socket, short
     * enough that the next look checks again.
     */
    const val UNCONFIRMED_FRESH_FOR_MS = 15_000L

    /** A record written before a SOCKS generation was stored. */
    const val NO_SESSION = -1

    data class Record(
        val key: String,
        val outcome: ExplorerProbeOutcome,
        val atMillis: Long,
        val socksGeneration: Int = NO_SESSION,
        val socksEndpoint: String? = null,
    )

    enum class Plan {
        USE_FRESH,
        REPROBE_KEEPING_LAST,
        PROBE_UNKNOWN,
    }

    data class Decision(
        val plan: Plan,
        val outcome: ExplorerProbeOutcome,
    )

    fun decide(
        record: Record?,
        key: String,
        nowMillis: Long,
        freshForMs: Long = FRESH_FOR_MS,
        unconfirmedFreshForMs: Long = UNCONFIRMED_FRESH_FOR_MS,
    ): Decision {
        if (record == null || record.key != key || record.outcome == ExplorerProbeOutcome.PENDING) {
            return Decision(Plan.PROBE_UNKNOWN, ExplorerProbeOutcome.PENDING)
        }
        val window = if (record.outcome == ExplorerProbeOutcome.UNCONFIRMED) {
            unconfirmedFreshForMs
        } else {
            freshForMs
        }
        val age = nowMillis - record.atMillis
        val fresh = age in 0..window
        if (!fresh && record.outcome == ExplorerProbeOutcome.REACHABLE) {
            if (age < 0) {
                return Decision(Plan.PROBE_UNKNOWN, ExplorerProbeOutcome.PENDING)
            }
            // Older than the freshness window: still the last-known
            // good state. Re-check in the background and hold green
            // for the liveliness grace, which is measured from the
            // start of that check.
            return Decision(Plan.REPROBE_KEEPING_LAST, record.outcome)
        }
        val plan = if (fresh) Plan.USE_FRESH else Plan.REPROBE_KEEPING_LAST
        return Decision(plan, record.outcome)
    }
}

enum class ExplorerHealth {
    CHECKING,
    TOR_STARTING,
    BOUND,
    THIRD_PARTY,
    NONE,
    UNREACHABLE,
    UNCONFIRMED,
    TOR_REQUIRED,
}

data class ExplorerHealthState(
    val health: ExplorerHealth,
    val hostLabel: String?,
)

fun explorerHealth(
    resolution: ExplorerBinding.ExplorerResolution,
    torReady: Boolean,
    torInProgress: Boolean,
    proxyAvailable: Boolean,
    probe: ExplorerProbeOutcome,
): ExplorerHealthState {
    val bound = resolution as? ExplorerBinding.ExplorerResolution.Bound
        ?: return ExplorerHealthState(ExplorerHealth.NONE, null)
    val label = ExplorerBinding.hostLabel(bound)
    if (explorerProbeRoute(torReady, proxyAvailable) != ExplorerProbeRoute.TOR) {
        val waiting = if (torInProgress) ExplorerHealth.TOR_STARTING else ExplorerHealth.TOR_REQUIRED
        return ExplorerHealthState(waiting, label)
    }
    return when (probe) {
        ExplorerProbeOutcome.PENDING ->
            ExplorerHealthState(ExplorerHealth.CHECKING, label)
        ExplorerProbeOutcome.UNREACHABLE ->
            ExplorerHealthState(ExplorerHealth.UNREACHABLE, label)
        ExplorerProbeOutcome.UNCONFIRMED ->
            ExplorerHealthState(ExplorerHealth.UNCONFIRMED, label)
        ExplorerProbeOutcome.REACHABLE -> {
            val shown = if (bound.kind == ExplorerBinding.ExplorerKind.PAIRED) {
                ExplorerHealth.BOUND
            } else {
                ExplorerHealth.THIRD_PARTY
            }
            ExplorerHealthState(shown, label)
        }
    }
}

/**
 * Operator name and flag under the Block Explorer row. Only a green
 * paired row shows it. Checking, unreachable, and every other state
 * leave the line blank.
 */
fun explorerOperatorVisible(health: ExplorerHealth, operator: String?): Boolean {
    if (health != ExplorerHealth.BOUND) return false
    return !operator.isNullOrBlank()
}

/** "Checking… 12s". The count is whole seconds, rounded down. */
fun explorerCheckingLabel(elapsedMs: Long): String {
    val seconds = elapsedMs.coerceAtLeast(0L) / 1_000L
    return "Checking… ${seconds}s"
}

/**
 * "Tap to retry" follows the shared liveliness rule: only after
 * the grace window, or at once on a hard failure. [showRetry] is
 * that decision; [health] still hides the control on a finished
 * green row.
 */
fun explorerRowRetryable(health: ExplorerHealth, showRetry: Boolean): Boolean {
    if (!showRetry) return false
    return health == ExplorerHealth.CHECKING ||
        health == ExplorerHealth.UNREACHABLE ||
        health == ExplorerHealth.UNCONFIRMED ||
        health == ExplorerHealth.TOR_STARTING
}

fun explorerRowRetryable(health: ExplorerHealth): Boolean =
    explorerRowRetryable(health, showRetry = true)

/**
 * Second line under the Block Explorer row. The operator name is
 * only there when the row is green. "Tap to retry" is shown only
 * when [showRetry] is true.
 */
fun explorerDetailText(
    health: ExplorerHealth,
    operator: String?,
    showRetry: Boolean = false,
): String? {
    if (explorerOperatorVisible(health, operator)) return operator
    if (explorerRowRetryable(health, showRetry)) return "Tap to retry"
    return null
}
