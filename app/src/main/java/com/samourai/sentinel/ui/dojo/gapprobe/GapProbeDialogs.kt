package com.samourai.sentinel.ui.dojo.gapprobe

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import android.os.PersistableBundle

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.util.apiScope
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

/**
 * "Check for missed addresses": the gap probe's dialogs. Confirm, then a
 * progress dialog with Cancel, then the result. Cancel and errors still
 * show what was checked before the stop.
 *
 * Entry points: the collection overflow menu, and Settings next to
 * Rescan xpub. [pickAndRun] is the shared account picker used by both
 * Settings and the collection All tab. [confirmAndRun] starts the check
 * for one already-chosen account.
 */
object GapProbeDialogs {

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val transactionsRepository: TransactionsRepository by inject(TransactionsRepository::class.java)

    /**
     * Probeable accounts in [collections], labelled with the collection
     * name when more than one collection has one, so the picker can tell
     * them apart.
     */
    fun targetsFrom(collections: List<PubKeyCollection>): List<GapProbeTarget> {
        val groups = collections.map { c ->
            c to c.pubs.filter { isProbeable(it) }
        }.filter { it.second.isNotEmpty() }
        val many = groups.size > 1
        return groups.flatMap { (c, pubs) ->
            pubs.map { pub ->
                val label = if (many && c.collectionLabel.isNotBlank()) {
                    "${c.collectionLabel} / ${pub.label}"
                } else {
                    pub.label
                }
                GapProbeTarget(pub, c.id, label)
            }
        }
    }

    /**
     * Starts the check for [targets]. One account runs at once; more than
     * one opens the "Which account?" picker first. An empty list is
     * reported, not started.
     */
    fun pickAndRun(activity: AppCompatActivity, targets: List<GapProbeTarget>) {
        when {
            targets.isEmpty() -> info(activity, activity.getString(R.string.gap_probe_no_accounts))
            targets.size == 1 -> confirmAndRun(activity, targets[0].pub, targets[0].collectionId)
            else -> MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.gap_probe_pick_account))
                .setItems(targets.map { it.label }.toTypedArray()) { _, which ->
                    confirmAndRun(activity, targets[which].pub, targets[which].collectionId)
                }
                .setNegativeButton(activity.getString(R.string.cancel), null)
                .show()
        }
    }


    fun confirmAndRun(activity: AppCompatActivity, pub: PubKeyModel, collectionId: String?) {
        if (!prefsUtil.isAPIEndpointEnabled()) {
            info(activity, activity.getString(R.string.gap_probe_no_dojo))
            return
        }
        val params = SentinelState.getNetworkParam()
        if (!isProbeable(pub) || params == null) {
            info(activity, activity.getString(R.string.gap_probe_unsupported_key))
            return
        }
        val deriver = try {
            HdAddressDeriver(params, pub.pubKey, pub.type)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e("gap-probe key %s", e.javaClass.simpleName)
            info(activity, activity.getString(R.string.gap_probe_unsupported_key))
            return
        }
        val windows = probeWindows(pub)
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.gap_probe_title))
            .setMessage(
                activity.getString(
                    R.string.gap_probe_confirm_message,
                    GapProbeConfig.LOOKAHEAD,
                    windows[CHAIN_RECEIVE].start,
                    windows[CHAIN_CHANGE].start,
                )
            )
            .setPositiveButton(activity.getString(R.string.gap_probe_start)) { _, _ ->
                run(activity, pub, collectionId, GapProbeRun(windows, deriver, DojoSeenSource { apiService.getSeen(it) }))
            }
            .setNegativeButton(activity.getString(R.string.cancel), null)
            .show()
    }

    private fun run(activity: AppCompatActivity, pub: PubKeyModel, collectionId: String?, probe: GapProbeRun) {
        var job: Job? = null
        val progress = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.gap_probe_title))
            .setMessage(activity.getString(R.string.gap_probe_progress, 0, probe.total))
            .setCancelable(false)
            .setNegativeButton(activity.getString(R.string.cancel)) { _, _ -> job?.cancel() }
            .show()

        // The activity's scope: leaving the screen stops the probe, and
        // there is nothing on the Dojo to finish.
        job = activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                probe.run { asked, total ->
                    activity.runOnUiThread {
                        if (progress.isShowing) {
                            progress.setMessage(activity.getString(R.string.gap_probe_progress, asked, total))
                        }
                    }
                }
            }
            dismiss(progress)
            showResult(activity, pub, collectionId, result)
        }
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                activity.runOnUiThread {
                    dismiss(progress)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showResult(activity, pub, collectionId, probe.snapshot(GapProbeStatus.CANCELLED))
                    }
                }
            }
        }
    }

    private fun showResult(activity: AppCompatActivity, pub: PubKeyModel, collectionId: String?, result: GapProbeResult) {
        if (result.error != null) Timber.e("gap-probe stopped %s", result.error.javaClass.simpleName)
        // A run stopped as implausible keeps nothing it found.
        val added = result.anyUsed && collectionId != null && result.status != GapProbeStatus.IMPLAUSIBLE
        // The store update runs on apiScope so it outlives this screen;
        // the dialog waits for it only to say how many were not kept.
        val adding = if (added) addToAccount(collectionId!!, pub, result) else null
        activity.lifecycleScope.launch {
            val dropped = adding?.await() ?: 0
            if (activity.isFinishing || activity.isDestroyed) return@launch
            var text = resultText(activity, result, added)
            if (dropped > 0) {
                text += "\n\n" + activity.getString(R.string.gap_probe_cap_reached, dropped, GapProbeConfig.MAX_FOUND_PER_CHAIN)
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.gap_probe_title))
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    /**
     * Keeps the found addresses and refreshes the collection, which
     * merges them into the account. The Dojo imports each one on that
     * first read. Returns how many found addresses were not kept
     * because the account is at [GapProbeConfig.MAX_FOUND_PER_CHAIN].
     */
    private fun addToAccount(collectionId: String, pub: PubKeyModel, result: GapProbeResult): Deferred<Int> =
        apiScope.async {
            var dropped = 0
            try {
                FoundBeyondStore.shared.update {
                    mergeFound(it, collectionId, pub.pubKey, result.used, System.currentTimeMillis())
                }
                dropped = notKept(FoundBeyondStore.shared.load(), collectionId, result.used)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e("gap-probe add %s", e.javaClass.simpleName)
                return@async 0
            }
            launch {
                try {
                    transactionsRepository.fetchFromServer(collectionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e("gap-probe refresh %s", e.javaClass.simpleName)
                }
            }
            dropped
        }

    /**
     * "Forget found addresses": asks first, then drops the stored found
     * addresses of [pubs] in [collectionId] and refreshes, so their coins
     * leave the balance until the Dojo tracks them or the look-ahead runs
     * again.
     */
    fun confirmForget(activity: AppCompatActivity, collectionId: String, pubs: List<PubKeyModel>, count: Int) {
        if (count <= 0) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.gap_forget_title))
            .setMessage(activity.resources.getQuantityString(R.plurals.gap_forget_message, count, count))
            .setPositiveButton(activity.getString(R.string.gap_forget_confirm)) { _, _ ->
                apiScope.launch {
                    try {
                        forget(collectionId, pubs.map { it.pubKey }.toSet())
                        transactionsRepository.fetchFromServer(collectionId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e("gap-probe forget %s", e.javaClass.simpleName)
                    }
                }
            }
            .setNegativeButton(activity.getString(R.string.cancel), null)
            .show()
    }

    /** Drops the found addresses of [pubKeys] in [collectionId] and their unavailable marks. */
    internal fun forget(collectionId: String, pubKeys: Set<String>, store: FoundBeyondStore = FoundBeyondStore.shared) {
        store.forget(collectionId, pubKeys)
        pubKeys.forEach { FoundReadHealth.clear(collectionId, it) }
    }

    internal fun resultText(context: Context, r: GapProbeResult, added: Boolean): String {
        if (r.status == GapProbeStatus.UNSUPPORTED && r.asked == 0) {
            return context.getString(R.string.gap_probe_unsupported_dojo)
        }
        // A cancel or error before any address was checked is not "none
        // found in the part that was checked" — nothing was checked.
        if (r.status == GapProbeStatus.IMPLAUSIBLE) {
            return context.getString(R.string.gap_probe_implausible, r.asked, r.total)
        }
        if (r.asked == 0 && (r.status == GapProbeStatus.CANCELLED || r.status == GapProbeStatus.FAILED)) {
            return context.getString(
                if (r.status == GapProbeStatus.CANCELLED) R.string.gap_probe_nothing_checked_cancelled
                else R.string.gap_probe_nothing_checked_failed
            )
        }
        val parts = mutableListOf<String>()
        when (r.status) {
            GapProbeStatus.CANCELLED -> parts += context.getString(R.string.gap_probe_cancelled, r.asked, r.total)
            GapProbeStatus.FAILED, GapProbeStatus.UNSUPPORTED ->
                parts += context.getString(R.string.gap_probe_failed, r.asked, r.total)
            GapProbeStatus.COMPLETE, GapProbeStatus.IMPLAUSIBLE -> Unit
        }
        if (r.unknown > 0) parts += context.getString(R.string.gap_probe_unknown, r.unknown)

        if (!r.anyUsed) {
            parts += if (r.isPartial) {
                context.getString(R.string.gap_probe_nothing_found_partial)
            } else {
                context.getString(
                    R.string.gap_probe_nothing_found,
                    r.receive.window.start, r.receive.window.endExclusive - 1,
                    r.change.window.start, r.change.window.endExclusive - 1,
                )
            }
            return parts.joinToString("\n\n")
        }

        val none = context.getString(R.string.gap_probe_none)
        parts += context.resources.getQuantityString(R.plurals.gap_probe_found, r.used.size, r.used.size)
        parts += listOf(
            context.getString(R.string.gap_probe_highest_receive, r.receive.highestUsedIndex?.toString() ?: none),
            context.getString(R.string.gap_probe_highest_change, r.change.highestUsedIndex?.toString() ?: none),
            context.getString(R.string.gap_probe_used_paths, usedPaths(r.used)),
        ).joinToString("\n")
        listOf(r.receive, r.change).filter { it.nearEdge }.forEach {
            parts += context.getString(R.string.gap_probe_near_edge, it.window.endExclusive - 1)
        }
        // One paragraph: added coins already count in Sentinel; the
        // operator still has to extend Dojo's own look-ahead.
        parts += context.getString(if (added) R.string.gap_probe_added else R.string.gap_probe_operator)
        return parts.joinToString("\n\n")
    }

    private fun usedPaths(used: List<UsedAddress>): String {
        val listed = used.take(GapProbeConfig.MAX_LISTED_PATHS).joinToString(", ") { "${it.chain}/${it.index}" }
        val more = used.size - GapProbeConfig.MAX_LISTED_PATHS
        return if (more > 0) "$listed (+$more)" else listed
    }

    private fun dismiss(dialog: AlertDialog) {
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: IllegalArgumentException) {
            // The window is already gone with its activity.
        }
    }

    private fun info(activity: AppCompatActivity, message: String) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.gap_probe_title))
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}

/**
 * The clip for a look-ahead report. The report carries the account's
 * public key, so like the Dojo pairing payload it is marked sensitive,
 * which keeps it out of the clipboard preview on Android 13+.
 */
internal fun gapReportClip(text: String, sdkInt: Int = Build.VERSION.SDK_INT): ClipData {
    val clip = ClipData.newPlainText("Dojo look-ahead report", text)
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}

/** One account the gap probe can check, with a label for the picker. */
data class GapProbeTarget(val pub: PubKeyModel, val collectionId: String, val label: String)
