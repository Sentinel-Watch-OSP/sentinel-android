package com.samourai.sentinel.ui.electrum

import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.electrum.ChainScan
import com.samourai.sentinel.electrum.DeepScanProgress
import com.samourai.sentinel.electrum.DeepScanResult
import com.samourai.sentinel.electrum.DeepScanVerdict
import com.samourai.sentinel.electrum.ElectrumClient
import com.samourai.sentinel.electrum.ElectrumConnector
import com.samourai.sentinel.electrum.ElectrumEndpoint
import com.samourai.sentinel.electrum.ElectrumReplyTooLarge
import com.samourai.sentinel.electrum.ElectrumTorNotReady
import com.samourai.sentinel.electrum.ElectrumWrongNetwork
import com.samourai.sentinel.electrum.KeyScripts
import com.samourai.sentinel.electrum.chooseElectrumServer
import com.samourai.sentinel.electrum.deepScan
import com.samourai.sentinel.electrum.deepScanVerdict
import com.samourai.sentinel.electrum.refreshDojoElectrum
import com.samourai.sentinel.electrum.shortElectrumLabel
import com.samourai.sentinel.electrum.verifyElectrumNetwork
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference

/**
 * Deep Scan: looks through one key's addresses with an Electrum server, with
 * a gap the user picks, and says whether the Dojo is missing any of it.
 *
 * Read only. Nothing found here changes balances, history or the Dojo; it
 * reports. The scan runs on the phone: addresses are derived locally and only
 * their script hashes go to the server, over Tor.
 */
object DeepScanFlow {

    /** Unused addresses in a row before a chain is done. */
    private val GAPS = intArrayOf(20, 100, 500, 1000)
    private const val DEFAULT_GAP_POSITION = 1

    /** Addresses per request. Small enough that a busy address rarely needs a split. */
    private const val BATCH_SIZE = 50

    /** At most 10,000 addresses per chain, whatever the gap. */
    private const val MAX_INDEX = 9_999

    private const val CLIENT_NAME = "Sentinel"
    private const val PROTOCOL_VERSION = "1.4"

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)

    fun start(activity: AppCompatActivity, key: PubKeyModel) {
        val type = key.type
        if (type == null || type == AddressTypes.ADDRESS) {
            info(activity, activity.getString(R.string.deep_scan_no_chains))
            return
        }
        chooseElectrumServer(prefsUtil.customElectrumUrl, prefsUtil.dojoElectrumUrl)?.let {
            confirm(activity, key, type, it.endpoint)
            return
        }
        if (!prefsUtil.isAPIEndpointEnabled()) {
            info(activity, activity.getString(R.string.deep_scan_no_server))
            return
        }
        val checking = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.deep_scan_title)
            .setMessage(R.string.deep_scan_checking_dojo)
            .setCancelable(false)
            .show()
        activity.lifecycleScope.launch {
            val endpoint = withContext(Dispatchers.IO) {
                try {
                    refreshDojoElectrum(apiService, prefsUtil)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e("Deep Scan: could not read the Dojo's services (%s)", e.javaClass.simpleName)
                    null
                } catch (e: ApiService.ApiNotConfigured) {
                    null
                }
            }
            checking.dismiss()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (endpoint == null) {
                info(activity, activity.getString(R.string.deep_scan_no_server))
            } else {
                confirm(activity, key, type, endpoint)
            }
        }
    }

    private fun confirm(
        activity: AppCompatActivity,
        key: PubKeyModel,
        type: AddressTypes,
        endpoint: ElectrumEndpoint,
    ) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val message = TextView(activity).apply {
            text = activity.getString(R.string.deep_scan_confirm_message, shortElectrumLabel(endpoint))
        }
        val gaps = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            GAPS.forEachIndexed { position, gap ->
                addView(RadioButton(activity).apply {
                    id = position + 1
                    text = activity.getString(R.string.deep_scan_gap_option, gap)
                })
            }
            check(DEFAULT_GAP_POSITION + 1)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(message)
            addView(gaps)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.deep_scan_title)
            .setView(container)
            .setPositiveButton(R.string.deep_scan_start) { _, _ ->
                val position = (gaps.checkedRadioButtonId - 1).coerceIn(0, GAPS.size - 1)
                scan(activity, key, type, endpoint, GAPS[position])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun scan(
        activity: AppCompatActivity,
        key: PubKeyModel,
        type: AddressTypes,
        endpoint: ElectrumEndpoint,
        gap: Int,
    ) {
        val params = SentinelState.getNetworkParam() ?: run {
            info(activity, activity.getString(R.string.deep_scan_error_no_network))
            return
        }
        val client = AtomicReference<ElectrumClient?>(null)
        val job = AtomicReference<Job?>(null)
        val progress = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.deep_scan_title)
            .setMessage(R.string.deep_scan_connecting)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ ->
                // Cancelling alone cannot interrupt a blocking socket read;
                // closing the client does.
                job.get()?.cancel()
                client.get()?.close()
            }
            .show()

        // Started only once recorded, so a Cancel tapped at once is not lost.
        val scanJob = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val outcome: Outcome = withContext(Dispatchers.IO) {
                try {
                    val scripts = KeyScripts(key.pubKey, type, params)
                    ElectrumConnector.open(endpoint).also { client.set(it) }.use { electrum ->
                        electrum.serverVersion(CLIENT_NAME, PROTOCOL_VERSION)
                        verifyElectrumNetwork(electrum, params)
                        val result = deepScan(
                            gap = gap,
                            batchSize = BATCH_SIZE,
                            maxIndex = MAX_INDEX,
                            scriptHashAt = scripts::scriptHashAt,
                            histories = { hashes ->
                                electrum.scriptHashHistories(hashes).map { history ->
                                    history.map { it.txHash }
                                }
                            },
                            onProgress = { step -> showProgress(activity, progress, step) },
                        )
                        Outcome.Done(result)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Class only: a message can carry the server's host.
                    Timber.e("Deep Scan failed (%s)", e.javaClass.simpleName)
                    Outcome.Failed(failureText(activity, e))
                }
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            progress.dismiss()
            when (outcome) {
                is Outcome.Done -> info(activity, resultText(activity, key, outcome.result))
                is Outcome.Failed -> info(activity, outcome.message)
            }
        }
        // However the scan ends - finished, Cancel, or the screen going away -
        // close the connection, which also frees a read still blocked on it.
        scanJob.invokeOnCompletion { client.get()?.close() }
        job.set(scanJob)
        scanJob.start()
    }

    private sealed class Outcome {
        class Done(val result: DeepScanResult) : Outcome()
        class Failed(val message: String) : Outcome()
    }

    private fun showProgress(activity: AppCompatActivity, dialog: AlertDialog, step: DeepScanProgress) {
        val lines = listOf(
            activity.getString(
                if (step.chain == 0) R.string.deep_scan_progress_receive else R.string.deep_scan_progress_change,
                step.checked
            ),
            if (step.highestUsed >= 0) {
                activity.getString(R.string.deep_scan_progress_highest, step.highestUsed)
            } else {
                activity.getString(R.string.deep_scan_progress_none_used)
            },
            activity.getString(R.string.deep_scan_progress_transactions, step.transactions),
        )
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) dialog.setMessage(lines.joinToString("\n"))
        }
    }

    private fun resultText(activity: AppCompatActivity, key: PubKeyModel, result: DeepScanResult): String {
        val lines = mutableListOf(
            chainLine(activity, R.string.deep_scan_receive, result.receive),
            chainLine(activity, R.string.deep_scan_change, result.change),
            activity.getString(R.string.deep_scan_result_transactions, result.transactions),
        )
        // The comparison only means something when a Dojo has been reporting
        // this key's indices.
        if (prefsUtil.isAPIEndpointEnabled()) {
            lines += activity.getString(R.string.deep_scan_result_dojo, key.account_index, key.change_index)
            lines += activity.getString(
                when (deepScanVerdict(result, key.account_index, key.change_index)) {
                    DeepScanVerdict.BEYOND_DOJO -> R.string.deep_scan_verdict_beyond
                    DeepScanVerdict.WITHIN_DOJO -> R.string.deep_scan_verdict_within
                    DeepScanVerdict.NOTHING_FOUND -> R.string.deep_scan_verdict_nothing
                }
            )
        } else if (result.receive.highestUsed < 0 && result.change.highestUsed < 0) {
            lines += activity.getString(R.string.deep_scan_verdict_nothing)
        }
        if (result.receive.hitCap || result.change.hitCap) {
            lines += activity.getString(R.string.deep_scan_hit_cap, MAX_INDEX + 1)
        }
        return lines.joinToString("\n\n")
    }

    private fun chainLine(activity: AppCompatActivity, @StringRes name: Int, chain: ChainScan): String =
        if (chain.highestUsed >= 0) {
            activity.getString(
                R.string.deep_scan_result_chain_used,
                activity.getString(name), chain.highestUsed, chain.usedAddresses, chain.checked
            )
        } else {
            activity.getString(R.string.deep_scan_result_chain_unused, activity.getString(name), chain.checked)
        }

    private fun failureText(activity: AppCompatActivity, e: Exception): String = when (e) {
        is ElectrumTorNotReady -> activity.getString(R.string.deep_scan_error_tor)
        is ElectrumWrongNetwork -> activity.getString(R.string.deep_scan_error_network)
        is ElectrumReplyTooLarge -> activity.getString(
            R.string.deep_scan_failed, activity.getString(R.string.deep_scan_error_too_large)
        )
        else -> activity.getString(R.string.deep_scan_failed, e.message ?: e.javaClass.simpleName)
    }

    private fun info(activity: AppCompatActivity, message: String) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.deep_scan_title)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { d, _ -> d.dismiss() }
            .show()
    }
}
