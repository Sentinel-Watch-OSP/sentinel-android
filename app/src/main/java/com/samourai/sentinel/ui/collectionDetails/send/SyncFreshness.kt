package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.core.isSyncInFlight
import com.samourai.sentinel.data.repository.PubSyncHealth
import java.text.DateFormat
import java.util.Date

/**
 * #729: can Sentinel say an own address is unused right now?
 *
 * The answer is only as good as the last Dojo answer the app applied
 * for the key the address comes from. The real sources, none of them
 * invented for this feature:
 * - [SyncStateBus]: a round is in flight (Syncing, or WaitingForTor
 *   with the round deferred), so the history and counters Send reads
 *   are about to change;
 * - [PubSyncHealth] failure marks: that key's last sync failed
 *   (Transport, Dojo, Local or Oversize), cleared by its next success;
 * - [PubSyncHealth.hasIncompleteHistory]: the last applied answer
 *   lost a history page or hit the row cap;
 * - [PubSyncHealth.syncedAtMillis]: when the key last synced in this
 *   process. A key that has not synced since launch has only the
 *   previous session's data (the stored counter and history), which is
 *   exactly the gap #766's in-memory recently-paid list leaves after a
 *   process restart.
 * Nothing here is persisted, and nothing blocks a send: the states only
 * decide a short note.
 */
internal enum class FreshnessState {
    /** Every key synced in this process, last answer complete, no round in flight. */
    CONFIRMED,

    /** A sync round is in flight. */
    SYNCING,

    /** The last sync of a key failed. */
    FAILED,

    /** The last answer for a key did not carry all of its history. */
    INCOMPLETE,

    /** A key has not synced since the app started. */
    NOT_SYNCED,

    /**
     * Only for an address already picked: a sync finished after the
     * pick and the walk no longer lands on that address, so it may
     * have been used since.
     */
    CHANGED,
}

/**
 * The one decision. Priority when several hold: a round in flight
 * (what is happening now, and it clears or refreshes the note when it
 * ends), then a failed key, then an incomplete history, then a key not
 * synced since launch.
 */
internal fun freshnessStateOf(
    pubKeys: Collection<String>,
    roundInFlight: Boolean,
    isFailed: (String) -> Boolean,
    isIncomplete: (String) -> Boolean,
    hasSynced: (String) -> Boolean,
): FreshnessState = when {
    roundInFlight -> FreshnessState.SYNCING
    pubKeys.any(isFailed) -> FreshnessState.FAILED
    pubKeys.any(isIncomplete) -> FreshnessState.INCOMPLETE
    pubKeys.any { !hasSynced(it) } -> FreshnessState.NOT_SYNCED
    else -> FreshnessState.CONFIRMED
}

/**
 * Whether a sync round is in flight, read from the process-wide sync
 * state. The bus alone decides: a terminal state is posted before the
 * round's own flag clears, and a refresh keyed on that post must not
 * see the round as still running.
 */
internal fun syncRoundInFlight(): Boolean =
    isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)

/** [freshnessStateOf] against the live sources, for the keys an address depends on. */
internal fun currentFreshnessState(pubKeys: Collection<String>): FreshnessState =
    freshnessStateOf(
        pubKeys = pubKeys,
        roundInFlight = syncRoundInFlight(),
        isFailed = { PubSyncHealth.isHidden(it) },
        isIncomplete = { PubSyncHealth.hasIncompleteHistory(it) },
        hasSynced = { PubSyncHealth.syncedAtMillis(it) != null },
    )

/**
 * The last time a sync was PROVEN for [pubKeys] in this process (the
 * oldest of them), or 0 when any key has not been proven in this
 * process (including after an unproven first round, or after a
 * restart). The collection's stored refresh time is never used: an
 * unproven round writes that time, and the note would then show it
 * as the last sync. 0 is shown as "never".
 */
internal fun lastGoodSyncOf(pubKeys: Collection<String>): Long {
    val times = pubKeys.map { PubSyncHealth.syncedAtMillis(it) }
    return if (times.isNotEmpty() && times.all { it != null }) times.minOf { it!! } else 0L
}

/** #844: how long a view-triggered refresh trusts a proven sync. */
internal const val VIEW_TRIGGERED_REFRESH_WINDOW_MS = 60_000L

/**
 * #844: whether every key of [pubKeys] was proven synced in this
 * process within [VIEW_TRIGGERED_REFRESH_WINDOW_MS]. A key with no
 * proven sync reads as not fresh, so a view trigger errs on the
 * side of asking for a refresh, never on the side of trusting a key
 * with no proof.
 */
internal fun collectionFreshWithin(
    pubKeys: Collection<String>,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    val last = lastGoodSyncOf(pubKeys)
    // A stamp later than now means the wall clock moved backward
    // since that sync (a manual Date and Time change, or a large
    // clock correction). Its age is unknown, so it is not fresh and
    // the view trigger asks for a refresh.
    val age = nowMs - last
    return last > 0L && age >= 0L && age <= VIEW_TRIGGERED_REFRESH_WINDOW_MS
}

/**
 * The more cautious of two states: [a] unless it is CONFIRMED, else [b].
 * It is a first-wins pick, not a ranking: callers pass the state read
 * before a walk as [a] and the one read after as [b], so a round that
 * started or ended mid-walk still counts.
 */
internal fun worseFreshness(a: FreshnessState, b: FreshnessState): FreshnessState =
    if (a == FreshnessState.CONFIRMED) b else a

/**
 * What the screen says: [state] (never CONFIRMED), the collection it
 * is about, and the last time that collection synced ([lastGoodSync],
 * 0 for never; see [lastGoodSyncOf]: a time proven in this process,
 * otherwise never, never a stored time an unproven round may have written).
 */
internal data class FreshnessNote(
    val state: FreshnessState,
    val collectionLabel: String,
    val lastGoodSync: Long,
)

internal fun freshnessNoteFor(state: FreshnessState, collectionLabel: String, lastGoodSync: Long): FreshnessNote? =
    if (state == FreshnessState.CONFIRMED) null else FreshnessNote(state, collectionLabel, lastGoodSync)

private fun defaultTimeFormat(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

/**
 * The one message, on the picker's result, the swap card and the
 * review: "Sentinel couldn't confirm this address is unused yet: why.
 * Last synced: when."
 */
internal fun freshnessNoteText(
    ctx: Context,
    note: FreshnessNote,
    format: (Long) -> String = ::defaultTimeFormat,
): String {
    val name = freshnessCollectionName(ctx, note.collectionLabel)
    val last = if (note.lastGoodSync > 0L) format(note.lastGoodSync) else ctx.getString(R.string.send_reuse_sync_never)
    return ctx.getString(
        when (note.state) {
            FreshnessState.SYNCING -> R.string.send_freshness_syncing
            FreshnessState.FAILED -> R.string.send_freshness_failed
            FreshnessState.INCOMPLETE -> R.string.send_freshness_incomplete
            FreshnessState.NOT_SYNCED -> R.string.send_freshness_not_synced
            FreshnessState.CHANGED -> R.string.send_freshness_changed
            FreshnessState.CONFIRMED -> error("a confirmed state has no note")
        },
        name,
        last,
    )
}
