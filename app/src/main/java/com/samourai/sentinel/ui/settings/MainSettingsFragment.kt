package com.samourai.sentinel.ui.settings;

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import androidx.preference.CheckBoxPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinAttemptThrottle
import com.samourai.sentinel.core.access.PinMaterialStore
import com.samourai.sentinel.core.access.PrefsPinAttemptStore
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.core.access.PrefsPinMaterialStore
import com.samourai.sentinel.core.access.UnlockResult
import com.samourai.sentinel.core.access.UnavailableReason
import com.samourai.sentinel.data.db.LegacySentinelDat
import com.samourai.sentinel.data.db.LegacySentinelNotice
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.data.db.legacySentinelBesideFiles
import com.samourai.sentinel.data.db.legacySentinelNotice
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.ui.fragments.ImportLabelsScanBottomSheet
import java.io.StringReader
import com.samourai.sentinel.data.repository.ImportResult
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.disguise.DisguiseController
import com.samourai.sentinel.disguise.DisguiseCoordinator
import com.samourai.sentinel.disguise.TaskCloser
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.MigrationActivity
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.PubKeyRescanner
import com.samourai.sentinel.ui.dojo.gapprobe.GapProbeDialogs
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.home.fiatDisabledPreference
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.utils.startDocumentPickerForResult
import com.samourai.sentinel.ui.views.KdfProgressOverlay
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.ui.views.alertWithInput
import com.samourai.sentinel.ui.views.applyScreenshotPolicy
import com.samourai.sentinel.ui.views.screenshotsBlocked
import com.samourai.sentinel.ui.views.confirm
import com.samourai.sentinel.ui.webview.ExplorerBinding
import com.samourai.sentinel.ui.webview.ExplorerOpener
import com.samourai.sentinel.ui.webview.ExplorerOptions
import com.samourai.sentinel.ui.webview.ExplorerOptionsBottomSheet
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.util.CollectionsNotLoadedException
import com.samourai.sentinel.util.ExportImportUtil
import com.samourai.sentinel.util.ImportLimits
import com.samourai.sentinel.util.UtxoMetaUtil
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class MainSettingsFragment : PreferenceFragmentCompat() {

    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java);
    private val roomDb: SentinelRoomDb by inject(SentinelRoomDb::class.java);
    private val accessFactory: AccessFactory by inject(AccessFactory::class.java);
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java);
    private val exchangeRateRepository: ExchangeRateRepository by inject(ExchangeRateRepository::class.java);
    private val explorerRepository: ExplorerRepository by inject(ExplorerRepository::class.java);
    private val bip329Importer: Bip329Importer by inject(Bip329Importer::class.java);
    private val bip329Exporter: Bip329Exporter by inject(Bip329Exporter::class.java);
    private val dojoUtility: DojoUtility by inject(DojoUtility::class.java);
    private val settingsScope = CoroutineScope(context = Dispatchers.Main)
    private var exportedBackUp: String? = null

    /** #355: waiting room for the settings-side Argon2id runs. */
    private val kdfOverlay by lazy { KdfProgressOverlay(requireActivity()) }

    private var gateBusy = false

    /** #791: true while a PIN removal check runs, so a second entry waits. */
    private var removeBusy = false

    internal var gatePinVerifier: (String) -> UnlockResult = { pin -> PinVault(prefsUtil).verify(pin) }

    /**
     * #708: test hook so a mid-flight dismiss can be observed before the
     * disable result is applied. Production uses PinVault.disable.
     */
    internal var removePinDisabler: (pin: String, filesDir: File) -> Boolean =
        { pin, filesDir ->
            PinVault(prefsUtil).disable(
                pin,
                appWalletPayloads(filesDir),
                LegacySentinelDat(legacySentinelBesideFiles(filesDir)),
            )
        }

    /**
     * Hide as Tasks: the launcher switch, the stored setting, the to-do
     * list and payment notifications. Tests replace it to inject a failing
     * package manager.
     */
    internal var disguiseCoordinatorProvider: () -> DisguiseCoordinator =
        { DisguiseCoordinator.forApp(requireContext(), prefsUtil) }

    /** Closes Sentinel's task after the switch. Tests replace it. */
    internal var taskCloser: (Activity) -> Unit = { TaskCloser.closeWholeTask(it) }

    /** The countdown on the first Hide as Tasks confirmation. */
    private val countdownHandler = Handler(Looper.getMainLooper())
    private var hideCountdown: Runnable? = null

    private fun cancelHideCountdown() {
        hideCountdown?.let { countdownHandler.removeCallbacks(it) }
        hideCountdown = null
    }

    /**
     * #220: first pin of a set-pin flow. Memory of this fragment instance
     * only. A recreated fragment has none, and the confirm pad is closed.
     */
    private var pendingNewPin: String? = null

    /** #288: the destructive actions that ask for the PIN first. */
    private enum class GatedAction { EXPORT, ERASE, HIDE_ON, HIDE_OFF }

    /**
     * #288: which action a successful PIN entry should run. Memory of this
     * fragment instance only, for the same reason as [pendingNewPin] (#220):
     * a recreated fragment must not inherit an authorisation it never saw
     * granted, so the pad is closed instead.
     */
    private var pendingGatedAction: GatedAction? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parentFragmentManager.setFragmentResultListener(REQUEST_KEY_PIN_ENTER, this) { _, bundle ->
            parentFragmentManager.clearFragmentResult(REQUEST_KEY_PIN_ENTER)
            onPinEntered(bundle.getString(LockScreenDialog.RESULT_PIN).orEmpty())
        }
        parentFragmentManager.setFragmentResultListener(REQUEST_KEY_PIN_CONFIRM, this) { _, bundle ->
            parentFragmentManager.clearFragmentResult(REQUEST_KEY_PIN_CONFIRM)
            onPinConfirmed(bundle.getString(LockScreenDialog.RESULT_PIN).orEmpty())
        }
        parentFragmentManager.setFragmentResultListener(REQUEST_KEY_PIN_GATE, this) { _, bundle ->
            parentFragmentManager.clearFragmentResult(REQUEST_KEY_PIN_GATE)
            onGatePinEntered(bundle.getString(LockScreenDialog.RESULT_PIN).orEmpty())
        }
        parentFragmentManager.setFragmentResultListener(ExplorerOptionsBottomSheet.REQUEST_KEY, this) { _, bundle ->
            parentFragmentManager.clearFragmentResult(ExplorerOptionsBottomSheet.REQUEST_KEY)
            onExplorerOptionChosen(bundle)
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.main_preferences, rootKey)
        // Shown from onResume only when sentinel.dat is still on disk.
        findPreference<Preference>("legacySentinel")?.isVisible = false
    }

    /**
     * #296: the pad's presence is the only thing that decides whether the
     * screen behind it is exposed, and it comes and goes through the back
     * stack - Back, a successful entry, and recreation all land here, so one
     * listener covers every path instead of pairing a set with a restore at
     * each call site.
     */
    private val padBackStackListener = FragmentManager.OnBackStackChangedListener {
        syncPadAccessibility()
    }

    /**
     * #296: any pad over this screen hides the content behind it from
     * accessibility services.
     */
    private fun syncPadAccessibility() {
        val padShowing = parentFragmentManager.findFragmentByTag(TAG_PIN_ENTER) != null ||
            parentFragmentManager.findFragmentByTag(TAG_PIN_CONFIRM) != null ||
            // #288: the gate pad covers the screen the same way; it
            // post-dates #333's two-tag check.
            parentFragmentManager.findFragmentByTag(TAG_PIN_GATE) != null
        (activity as? SettingsActivity)?.setContentHiddenFromAccessibility(padShowing)
    }

    override fun onDestroyView() {
        kdfOverlay.dismiss()
        cancelHideCountdown()
        gateBusy = false
        parentFragmentManager.removeOnBackStackChangedListener(padBackStackListener)
        // Leaving the screen with the flag still set would keep Settings
        // hidden from accessibility for the rest of the activity's life.
        (activity as? SettingsActivity)?.setContentHiddenFromAccessibility(false)
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        // Pairing can change while this screen is underneath the sheet.
        if (preferenceManager != null) setExplorerSettings()
        if (preferenceManager != null) refreshPinSealSummary()
        if (preferenceManager != null) refreshLegacySentinelNotice()
    }

    /**
     * #817: sentinel.dat from an older install is still on disk. The row
     * opens the migration screen, which imports it or removes it.
     */
    private fun refreshLegacySentinelNotice() {
        if (findPreference<Preference>("legacySentinel") == null) return
        if (!isAdded) return
        val dat = requireContext().openLegacySentinelDat()
        val pinConfigured = prefsUtil.isPinConfigured()
        settingsScope.launch {
            val notice = withContext(Dispatchers.IO) {
                legacySentinelNotice(dat.readForm(), pinConfigured)
            }
            if (!isAdded) return@launch
            val row = findPreference<Preference>("legacySentinel") ?: return@launch
            row.isVisible = notice != LegacySentinelNotice.HIDDEN
            row.summary = when (notice) {
                LegacySentinelNotice.WAITING_IN_CLEAR_UNCOVERED ->
                    getString(R.string.legacy_sentinel_summary_unprotected)
                LegacySentinelNotice.WAITING_IN_CLEAR ->
                    getString(R.string.legacy_sentinel_summary_clear)
                else -> getString(R.string.legacy_sentinel_summary)
            }
        }
    }

    /**
     * #790: while the stored PIN wrap is not sealed by the device keystore,
     * the PIN row says so. The state comes from the stored wrap, so the
     * warning stays until a later unlock seals it.
     */
    private fun refreshPinSealSummary() {
        val box = findPreference<CheckBoxPreference>("pinEnabled") ?: return
        box.summaryOn = pinEnabledSummary(PrefsPinMaterialStore(prefsUtil), requireContext().getString(R.string.pin_unsealed_warning))
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // #296: pad arrivals and departures all pass through the back
        // stack; one listener follows them.
        parentFragmentManager.addOnBackStackChangedListener(padBackStackListener)

        // #220: confirm step compared against pendingNewPin, which does not
        // survive recreation and must not be saved. Close that pad; the
        // enter pad underneath still posts to the listener above.
        view.post {
            if (!isAdded) return@post
            if (parentFragmentManager.findFragmentByTag(TAG_PIN_CONFIRM) != null && pendingNewPin == null) {
                parentFragmentManager.popBackStack()
            }
            // #288: likewise for the gate pad - without the action it was
            // opened for there is nothing to authorise.
            if (parentFragmentManager.findFragmentByTag(TAG_PIN_GATE) != null && pendingGatedAction == null) {
                parentFragmentManager.popBackStack()
            }
            // #296: a pad restored alongside this fragment never fires a
            // back-stack change, so settle the initial state here.
            syncPadAccessibility()
        }

        setExchangeSettings()
        setExplorerSettings()
        refreshLegacySentinelNotice()
        findPreference<Preference>("legacySentinel")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), MigrationActivity::class.java))
            true
        }

        val pineEntryCheckBox = findPreference<CheckBoxPreference>("pinEnabled")
        refreshPinSealSummary()
        pineEntryCheckBox?.let {
            it.setOnPreferenceChangeListener { _, newValue ->
                val enabling = newValue == true
                // Hide as Tasks needs the PIN: the way in is a public gesture.
                if (!enabling && prefsUtil.hideAsTasks == true) {
                    showHideNeedsPin(R.string.pin_remove_blocked_hidden)
                    return@setOnPreferenceChangeListener false
                }
                showPinDialog(
                    message = if (enabling) "Enter new pin code" else "Enter current pin code",
                    requestKey = REQUEST_KEY_PIN_ENTER,
                    purpose = if (enabling) LockScreenDialog.PURPOSE_SET else LockScreenDialog.PURPOSE_REMOVE,
                    tag = TAG_PIN_ENTER
                )
                false
            }
        }

        val hapticPin = findPreference<CheckBoxPreference>("haptic")
        hapticPin?.isChecked = prefsUtil.haptics ?: false
        hapticPin?.let { pref ->
            pref.setOnPreferenceClickListener {
                prefsUtil.haptics = pref.isChecked
                true
            }
        }

        val streetModePref = findPreference<CheckBoxPreference>("streetMode")
        streetModePref?.isChecked = prefsUtil.streetMode ?: false
        streetModePref?.let { pref ->
            pref.setOnPreferenceClickListener {
                prefsUtil.streetMode = pref.isChecked
                true
            }
        }

        // Hide as Tasks: the box only changes after the switch worked, so
        // the change is vetoed here and the flow below sets it.
        val hideAsTasksPref = findPreference<CheckBoxPreference>("hideAsTasks")
        hideAsTasksPref?.isChecked = prefsUtil.hideAsTasks == true
        hideAsTasksPref?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) confirmHide() else confirmShow()
            false
        }

        // Home reads PrefsUtil, not the checkbox widget. Copy the new
        // value across, same as street mode.
        val fiatPref = findPreference<CheckBoxPreference>("fiatDisabled")
        fiatPref?.isChecked = prefsUtil.fiatDisabled == true
        fiatPref?.setOnPreferenceChangeListener { _, newValue ->
            prefsUtil.fiatDisabled = fiatDisabledPreference(newValue)
            true
        }

        // #525: Disable Screenshots applies to this open window at the
        // moment the switch flips, not only on the next resume. The
        // Settings screen is where the value changes, so it was the
        // one window left capturable until the user left and returned.
        // applyScreenshotPolicy is both ways: on adds FLAG_SECURE, off
        // clears it. A showing PIN pad keeps the flag whatever the
        // setting says (SentinelActivity owns that on resume; a gate
        // pad cannot be showing while this switch is on screen).
        findPreference<CheckBoxPreference>("displaySecure")?.let { pref ->
            pref.setOnPreferenceChangeListener { _, newValue ->
                applyDisplaySecurePreference(newValue == true)
                true
            }
        }

        // Whirlpool auto-labeling toggle (#6). PrefsUtil-backed, same
        // as haptic. Turning it on shows an advisory. The stored value
        // is the checkbox; dismissing the dialog leaves it on.
        val whirlpoolAutoLabelsPref =
            findPreference<CheckBoxPreference>("whirlpoolAutoLabels")
        whirlpoolAutoLabelsPref?.isChecked =
            prefsUtil.whirlpoolAutoLabels ?: false
        whirlpoolAutoLabelsPref?.let { pref ->
            pref.setOnPreferenceClickListener {
                val enabled = pref.isChecked
                prefsUtil.whirlpoolAutoLabels = enabled
                if (enabled) {
                    showWhirlpoolAutoLabelsAdvisory()
                }
                true
            }
        }

        val clearWallet = findPreference<Preference>("clear")

        val shareErrorLog = findPreference<Preference>("shareErrorLog")
        shareErrorLog?.setOnPreferenceClickListener {
            val file = File("${requireActivity().cacheDir}/error_dump.log")

            if (file.exists()) {
                val intent = Intent()
                intent.action = Intent.ACTION_SEND
                intent.type = "text/plain"
                if (Build.VERSION.SDK_INT >= 24) {
                    //From API 24 sending FIle on intent ,require custom file provider
                    intent.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                            requireContext(),
                            requireContext()
                                    .packageName + ".provider", file))
                } else {
                    intent.putExtra(Intent.EXTRA_STREAM, Uri.fromFile(file))
                }
                requireActivity().startActivity(Intent.createChooser(intent, requireContext().getText(R.string.send_payment_code)))
            } else {
                Toast.makeText(requireContext(), "File does not exist", Toast.LENGTH_SHORT).show()
            }
            true
        }
        clearWallet?.setOnPreferenceClickListener {
            requirePin(GatedAction.ERASE)
            true
        }

        findPreference<Preference>("rescanXpub")
                ?.setOnPreferenceClickListener {
                    // No collection context here, so rescan every public key
                    // the app knows about - this entry point exists for the
                    // "my balance is wrong and I don't know which key" case.
                    // collectionsSnapshot(): the repository list is not public.
                    val collections = collectionRepository.collectionsSnapshot()
                    PubKeyRescanner.confirmAndRescan(
                        requireActivity() as SentinelActivity,
                        collections.flatMap { it.pubs },
                        collections.map { it.id }
                    )
                    true
                }

        findPreference<Preference>("gapProbe")
                ?.setOnPreferenceClickListener {
                    // No collection context here, so the same picker the
                    // collection All tab uses: every xpub, ypub and zpub
                    // account the app knows about.
                    GapProbeDialogs.pickAndRun(
                        requireActivity() as SentinelActivity,
                        GapProbeDialogs.targetsFrom(collectionRepository.collectionsSnapshot())
                    )
                    true
                }

        findPreference<Preference>("import")
                ?.setOnPreferenceClickListener {
                    startActivity(Intent(requireActivity(), ImportBackUpActivity::class.java))
                    true
                }
        findPreference<Preference>("export")
                ?.setOnPreferenceClickListener {
                    requirePin(GatedAction.EXPORT)
                    true
                }
        findPreference<Preference>("importLabels")
                ?.setOnPreferenceClickListener {
                    importLabels()
                    true
                }
        findPreference<Preference>("importLabelsQr")
                ?.setOnPreferenceClickListener {
                    showImportLabelsScanner()
                    true
                }
        findPreference<Preference>("exportLabels")
                ?.setOnPreferenceClickListener {
                    exportLabels()
                    true
                }
    }

    /**
     * Shown only when the toggle turns on. The checkbox is already
     * saved; this dialog does not change it.
     */
    private fun showWhirlpoolAutoLabelsAdvisory() {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.whirlpool_auto_labels_dialog_title))
            .setMessage(getString(R.string.whirlpool_auto_labels_dialog_message))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * #525: the switch's own window. The checkbox already persists the
     * value; this applies it to [activity]'s window right away so the
     * screen the user is on is not left capturable (on) or blocked
     * (off) until the next resume. [SentinelActivity.onResume] still
     * owns the value at every other entry.
     */
    private fun applyDisplaySecurePreference(newValue: Boolean) {
        // Hide as Tasks keeps the window secure whatever this switch says.
        val enabled = screenshotsBlocked(newValue, prefsUtil.hideAsTasks)
        activity?.window?.applyScreenshotPolicy(enabled)
    }

    private fun setExplorerSettings() {
        // Legacy Blockstream / Blockchair / empty values land on Paired
        // before the summary is painted. An existing mempool choice
        // stays the clearnet site.
        explorerRepository.resolution()
        findPreference<Preference>("explorerSelection")?.apply {
            summary = ExplorerOptions.summary(explorerRepository.facts())
            setOnPreferenceClickListener {
                if (!isAdded) return@setOnPreferenceClickListener true
                if (parentFragmentManager.findFragmentByTag(TAG_EXPLORER_OPTIONS) == null) {
                    ExplorerOptionsBottomSheet().show(parentFragmentManager, TAG_EXPLORER_OPTIONS)
                }
                true
            }
        }
    }

    private fun onExplorerOptionChosen(bundle: android.os.Bundle) {
        if (!isAdded) return
        val id = bundle.getString(ExplorerOptionsBottomSheet.EXTRA_ID)
            ?.let { runCatching { ExplorerOptions.Id.valueOf(it) }.getOrNull() }
        when (bundle.getString(ExplorerOptionsBottomSheet.EXTRA_ACTION)) {
            ExplorerOptionsBottomSheet.ACTION_CUSTOM -> promptForCustomExplorerUrl()
            ExplorerOptionsBottomSheet.ACTION_ADVISE -> {
                if (id != null) adviseThenPersist(id)
            }
            ExplorerOptionsBottomSheet.ACTION_SELECT -> {
                if (id != null) persistExplorer(id)
            }
        }
    }

    private fun adviseThenPersist(id: ExplorerOptions.Id) {
        val facts = explorerRepository.facts().copy(savedSelection = ExplorerOptions.persisted(id))
        val bound = ExplorerBinding.resolve(facts) as? ExplorerBinding.ExplorerResolution.Bound ?: return
        ExplorerOpener(requireContext()).confirmOption(id, bound.baseUrl) {
            persistExplorer(id)
        }
    }

    private fun persistExplorer(id: ExplorerOptions.Id) {
        prefsUtil.selectedExplorer = ExplorerOptions.persisted(id)
        setExplorerSettings()
    }

    private fun promptForCustomExplorerUrl() {
        (activity as SentinelActivity).alertWithInput(
            label = getString(R.string.explorer_custom_title),
            buttonLabel = getString(R.string.explorer_custom_save),
            value = prefsUtil.customExplorerUrl.orEmpty(),
            labelEditText = getString(R.string.explorer_custom_hint),
            maxLen = 256,
            onConfirm = { input ->
                val url = input.trim()
                if (url.isEmpty()) {
                    Toast.makeText(requireContext(), getString(R.string.explorer_custom_empty), Toast.LENGTH_SHORT).show()
                } else if (ExplorerOptions.customTemplateRejected(url)) {
                    // A backslash or a username makes Chromium open a
                    // different host than the address looks like.
                    Toast.makeText(requireContext(), getString(R.string.explorer_custom_rejected), Toast.LENGTH_SHORT).show()
                } else {
                    val save = {
                        prefsUtil.customExplorerUrl = url
                        prefsUtil.selectedExplorer = ExplorerRepository.CUSTOM_EXPLORER_NAME
                        setExplorerSettings()
                    }
                    if (ExplorerOptions.advisoryKey(ExplorerOptions.Id.CUSTOM, url) == null) {
                        save()
                    } else {
                        ExplorerOpener(requireContext()).confirmOption(ExplorerOptions.Id.CUSTOM, url, save)
                    }
                }
            }
        )
    }

    private fun setExchangeSettings() {

        fun setCurrencies() {
            prefsUtil.exchangeRate = -1L
            val entries: Array<CharSequence> = exchangeRateRepository.getCurrencies().toArray(arrayOfNulls<CharSequence>(exchangeRateRepository.getCurrencies().size))
            findPreference<ListPreference>("selectedCurrency")
                    ?.apply {
                        setEntries(entries)
                        entryValues = entries
                        value = prefsUtil.selectedCurrency
                        setOnPreferenceChangeListener { _, newValue ->
                            prefsUtil.selectedCurrency = newValue as String
                            exchangeRateRepository.fetch()
                            true
                        }
                    }

        }

        val entries: Array<CharSequence> = exchangeRateRepository.getExchanges().toArray(arrayOfNulls<CharSequence>(exchangeRateRepository.getExchanges().size))

        findPreference<ListPreference>("exchangeSelection")
                ?.apply {
                    setEntries(entries)
                    entryValues = entries
                    value = prefsUtil.exchangeSelection
                    setOnPreferenceChangeListener { preference, newValue ->
                        exchangeRateRepository.fetch()
                        prefsUtil.exchangeSelection = newValue as String
                        exchangeRateRepository.reloadChanges()
                        setCurrencies()
                        true
                    }
                }
        setCurrencies()

    }

    /**
     * #298: deletes every on-disk copy of every payload under app_wallet:
     * primary, rotated .bak and any staged .tmp, for all four stores
     * (collections, dojo, utxo.meta, fee).
     *
     * Every payload write rotates the previous file to <name>.bak, so
     * before this, a wipe left collections.payload.bak holding the real
     * xpubs encrypted under the old PIN, plus fee.payload.bak and
     * utxo.meta.payload.bak - recoverable by anyone who later learns the
     * old PIN or pulls the files out of a device backup. The Dojo leg is
     * already owned by clearDojo()'s #208 deleteAll; the sweep includes
     * the dojo payload again because absent files count as gone.
     *
     * Failures are logged, not propagated: the data is already gone
     * logically at this point, and a failed delete must not turn a
     * completed wipe into a reported error.
     */
    private fun erasePayloadFiles(filesDir: File) {
        // #786: the PIN settings are gone, so the folder is no longer
        // marked as protected. Left behind, the marker would refuse every
        // plaintext write of the next wallet. It goes before the payloads:
        // while they are still encrypted, they set the floor themselves.
        try {
            if (appWalletPayloads(filesDir).firstOrNull()?.clearProtectionMarker() == false) {
                Timber.w("Erase: the protection marker remains on disk")
            }
        } catch (e: Exception) {
            Timber.e(e, "Erase: could not clear the protection marker")
        }
        appWalletPayloads(filesDir).forEach { record ->
            try {
                if (!record.deleteAll()) {
                    Timber.w("Erase: copies of ${record.name} remain on disk")
                }
            } catch (e: Exception) {
                Timber.e(e, "Erase: could not delete payload ${record.name}")
            }
        }
    }

    private fun clearWallet() {
        val disguise = disguiseCoordinatorProvider()
        var message = "All collections will be erased, Dojo/server disconnected and settings reset"
        // The Tasks list lives outside the wallet data and goes with it.
        if (disguise.eraseWarningNeeded()) {
            message += "\n\n" + getString(R.string.erase_tasks_warning)
        }
        (activity as AppCompatActivity).confirm(label = "Are you sure?",
                message = message,
                positiveText = "Yes",
                negativeText = "No",
                onConfirm = { confirmed ->
                    if (confirmed) {
                        // #298: capture the payload dir on Main before the IO
                        // hop (#82 discipline) - requireContext() is a
                        // fragment call.
                        val payloadFilesDir = requireContext().filesDir
                        val noBackupDir = requireContext().noBackupFilesDir
                        val legacySentinel = requireContext().openLegacySentinelDat()
                        settingsScope.launch {
                            try {
                                // Public output scripts only, but a wipe
                                // must not leave the next wallet in this
                                // process inheriting the previous skips.
                                RecentlyPaidOwnAddresses.reset()
                                // The Sentinel icon comes back and the Tasks list
                                // goes before anything is wiped. If the icon can't
                                // be restored nothing is erased, so the user is not
                                // left with a hidden, empty app.
                                val restored = withContext(Dispatchers.IO) { disguise.restoreForErase() }
                                if (!restored) {
                                    (activity as AppCompatActivity).showFloatingSnackBar(
                                            parent_view = requireView(),
                                            text = getString(R.string.erase_icon_failed)
                                    )
                                    return@launch
                                }
                                SentinelTorManager.stop()
                                withContext(Dispatchers.IO) {
                                    eraseWalletData(
                                        payloadFilesDir = payloadFilesDir,
                                        noBackupDir = noBackupDir,
                                        prefsUtil = prefsUtil,
                                        eraseStoredRows = { roomDb.eraseStoredRows() },
                                        erasePayloadFiles = { erasePayloadFiles(payloadFilesDir) },
                                        legacySentinel = legacySentinel,
                                        clearDojo = { dojoUtility.clearDojo() },
                                        resetCollections = {
                                            collectionRepository.reset()
                                            UtxoMetaUtil.clearAll()
                                        },
                                    )
                                    // #164: no second stop() here - the pre-wipe
                                    // stop above already owns the shutdown; a
                                    // posthumous second call re-published STOPPING
                                    // after the observer's OFF and wedged the
                                    // state for process lifetime.
                                }
                                // Again after the wipe IO, so a broadcast
                                // that finished during the erase cannot
                                // leave skips for the next wallet.
                                RecentlyPaidOwnAddresses.reset()
                                startActivity(Intent(activity, HomeActivity::class.java).apply {
                                    // #528: CLEAR_TASK is ignored unless NEW_TASK is set too.
                                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                })
                                (activity as SettingsActivity).overridePendingTransition(R.anim.fade_in, R.anim.bottom_sheet_slide_out);
                                (activity as SettingsActivity).finish()
                            } catch (ex: Exception) {
                                withContext(Dispatchers.Main) {
                                    (activity as AppCompatActivity).showFloatingSnackBar(
                                            parent_view = requireView(),
                                            text = "Error : $ex"
                                    )
                                }
                            }
                        }
                    }
                }
        )
    }

    private fun showPinDialog(message: String, requestKey: String, purpose: String, tag: String) {
        if (parentFragmentManager.findFragmentByTag(tag) != null) return
        val dialog = LockScreenDialog.newInstance(
            message = message,
            requestKey = requestKey,
            purpose = purpose
        )
        parentFragmentManager.beginTransaction()
            .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
            .add(android.R.id.content, dialog, tag)
            // #440: name the record for its tag - a named, inclusive
            // pop can then close this pad and anything above it.
            .addToBackStack(tag)
            .commit()
    }

    /**
     * #288: asks for the current PIN before running [action].
     *
     * Export writes out every xpub and the Dojo pairing under a password the
     * person at the keyboard chooses, and Erase destroys the wallet - both
     * previously ran straight from a tap, so anyone holding the unlocked
     * phone could do either. Being inside the unlock window is not consent
     * for those two.
     *
     * With no PIN configured there is nothing to check and the action runs as
     * before; this gate is not a substitute for setting one.
     *
     * [LockScreenDialog.PURPOSE_GATE] posts the PIN in the fragment result.
     * [LockScreenDialog.PURPOSE_UNLOCK] is only the app unlock pad: it keeps
     * the PIN in the unlock handoff and posts an empty result, which this
     * listener would read as a blank PIN.
     */
    private fun requirePin(action: GatedAction) {
        if (!prefsUtil.isPinConfigured()) {
            runGatedAction(action)
            return
        }
        pendingGatedAction = action
        showPinDialog(
            message = "Enter current pin code",
            requestKey = REQUEST_KEY_PIN_GATE,
            purpose = LockScreenDialog.PURPOSE_GATE,
            tag = TAG_PIN_GATE
        )
    }

    private fun onGatePinEntered(pin: String) {
        val dialog = parentFragmentManager.findFragmentByTag(TAG_PIN_GATE) as? LockScreenDialog ?: return
        val action = pendingGatedAction
        if (action == null || !prefsUtil.isPinConfigured()) {
            // Nothing to authorise - the fragment was recreated, or the PIN
            // was removed while the pad was open.
            pendingGatedAction = null
            parentFragmentManager.popBackStack()
            return
        }
        if (gateBusy) return
        gateBusy = true
        kdfOverlay.show("Checking PIN\u2026")
        settingsScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    gatePinVerifier(pin)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.e(t, "PIN gate check failed")
                UnlockResult.Unavailable(getString(R.string.pin_unavailable))
            } finally {
                kdfOverlay.dismiss()
                gateBusy = false
            }
            if (!isAdded) return@launch
            val current = parentFragmentManager.findFragmentByTag(TAG_PIN_GATE) as? LockScreenDialog
            if (current !== dialog || !dialog.isAdded || dialog.view == null || dialog.isRemoving) {
                pendingGatedAction = null
                return@launch
            }
            when (result) {
                UnlockResult.Success -> {
                    // Consume the authorisation before running, so a replayed
                    // result cannot run the action twice.
                    pendingGatedAction = null
                    dialog.dismiss()
                    parentFragmentManager.popBackStack()
                    runGatedAction(action)
                }
                UnlockResult.WrongPin, UnlockResult.NotConfigured -> {
                    dialog.showError()
                }
                is UnlockResult.Unavailable -> {
                    // #790: a lost keystore key or missing PIN data is not
                    // worth a retry; say which layer failed.
                    val unavailable = if (result.reason == UnavailableReason.TRY_AGAIN) {
                        getString(R.string.pin_unavailable)
                    } else {
                        result.message
                    }
                    dialog.resetPad(unavailable)
                    context?.let { Toast.makeText(it, unavailable, Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun runGatedAction(action: GatedAction) {
        when (action) {
            GatedAction.EXPORT -> export()
            GatedAction.ERASE -> clearWallet()
            // The PIN could have been removed since the confirmations.
            GatedAction.HIDE_ON ->
                if (prefsUtil.isPinConfigured()) confirmClosing(true)
                else showHideNeedsPin(R.string.hide_as_tasks_pin_required_message)
            GatedAction.HIDE_OFF -> confirmClosing(false)
        }
    }

    /**
     * Turning Hide as Tasks on: the full confirmation with a 5-second
     * countdown on Continue, then a final confirm that repeats the gesture,
     * then the User PIN, then the switch. With no User PIN set it stops
     * at a dialog that says to set one first, and nothing changes.
     */
    private fun confirmHide() {
        if (!prefsUtil.isPinConfigured()) {
            showHideNeedsPin(R.string.hide_as_tasks_pin_required_message)
            return
        }
        val pinLine = getString(R.string.hide_as_tasks_pin_set)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide_as_tasks_confirm_title)
            .setMessage(
                getString(R.string.hide_as_tasks_confirm_message, pinLine, requireContext().packageName)
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.hide_as_tasks_continue) { _, _ -> confirmHideFinal() }
            .create()
        dialog.setOnShowListener { startHideCountdown(dialog) }
        dialog.setOnDismissListener { cancelHideCountdown() }
        dialog.show()
    }

    /** Hide as Tasks and the User PIN go together; this says why nothing changed. */
    private fun showHideNeedsPin(message: Int) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide_as_tasks_pin_required_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun startHideCountdown(dialog: AlertDialog) {
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        var left = (HIDE_COUNTDOWN_MS / 1_000).toInt()
        button.isEnabled = false
        button.text = getString(R.string.hide_as_tasks_continue_countdown, left)
        cancelHideCountdown()
        val tick = object : Runnable {
            override fun run() {
                left--
                if (left > 0) {
                    button.text = getString(R.string.hide_as_tasks_continue_countdown, left)
                    countdownHandler.postDelayed(this, 1_000)
                } else {
                    hideCountdown = null
                    button.text = getString(R.string.hide_as_tasks_continue)
                    button.isEnabled = true
                }
            }
        }
        hideCountdown = tick
        countdownHandler.postDelayed(tick, 1_000)
    }

    private fun confirmHideFinal() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide_as_tasks_final_title)
            .setMessage(R.string.hide_as_tasks_final_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.hide_as_tasks_final_confirm) { _, _ -> requirePin(GatedAction.HIDE_ON) }
            .show()
    }

    /**
     * Turning it off: one short confirm, then the User PIN, then the switch.
     * No PIN is asked when none is set (a hide from before the PIN was
     * required), so the way back always works.
     */
    private fun confirmShow() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.show_sentinel_confirm_title)
            .setMessage(R.string.show_sentinel_confirm_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.show_sentinel_confirm) { _, _ -> requirePin(GatedAction.HIDE_OFF) }
            .show()
    }

    /**
     * The last step before the switch: a dialog that can't be dismissed says
     * Sentinel will close. OK runs the switch and closes Sentinel's task.
     *
     * It comes first because the switch can end the screen under the user:
     * when Sentinel was opened from its own icon, disabling that launcher
     * entry makes Android 11 and later finish the whole task, with no dialog
     * to show afterwards. Asking first ends the toggle in a known state
     * whichever icon started it. Cancelling earlier, or never getting here,
     * leaves the icon and the setting as they were.
     */
    private fun confirmClosing(hidden: Boolean) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(if (hidden) R.string.disguise_closing_hidden else R.string.disguise_closing_shown)
            .setCancelable(false)
            .setPositiveButton(R.string.disguise_closing_ok) { _, _ -> switchAndClose(hidden) }
            .show()
    }

    /**
     * Runs the switch off the main thread, then closes Sentinel's whole task.
     * If the switch fails nothing changed and Sentinel stays open. Closing the
     * task doesn't stop Tor or end the process.
     */
    private fun switchAndClose(hidden: Boolean) {
        val host = requireActivity()
        val coordinator = disguiseCoordinatorProvider()
        settingsScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    coordinator.setHidden(hidden)
                } catch (e: Exception) {
                    Timber.e(e, "Hide as Tasks: switch failed")
                    DisguiseController.Result.FAILED
                }
            }
            if (result == DisguiseController.Result.FAILED) {
                if (isAdded) Toast.makeText(requireContext(), R.string.disguise_switch_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (isAdded) findPreference<CheckBoxPreference>("hideAsTasks")?.isChecked = hidden
            // The system may already have finished the screens; closing again is harmless.
            taskCloser(host)
        }
    }

    private fun onPinEntered(pin: String) {
        val dialog = parentFragmentManager.findFragmentByTag(TAG_PIN_ENTER) as? LockScreenDialog ?: return
        when (dialog.purpose) {
            LockScreenDialog.PURPOSE_SET -> {
                pendingNewPin = pin
                showPinDialog(
                    message = "Please Re-Enter Pin Code",
                    requestKey = REQUEST_KEY_PIN_CONFIRM,
                    purpose = LockScreenDialog.PURPOSE_CONFIRM,
                    tag = TAG_PIN_CONFIRM
                )
            }
            LockScreenDialog.PURPOSE_REMOVE -> {
                val box = findPreference<CheckBoxPreference>("pinEnabled") ?: return
                removePinCode(pin, dialog, box)
            }
        }
    }

    private fun onPinConfirmed(pin: String) {
        val dialog = parentFragmentManager.findFragmentByTag(TAG_PIN_CONFIRM) as? LockScreenDialog
        val first = pendingNewPin
        if (dialog == null || first == null) {
            pendingNewPin = null
            if (parentFragmentManager.findFragmentByTag(TAG_PIN_CONFIRM) != null) {
                parentFragmentManager.popBackStack()
            }
            return
        }
        if (pin == first) {
            val box = findPreference<CheckBoxPreference>("pinEnabled") ?: return
            pendingNewPin = null
            setPinCode(pin, box)
            // #440: this flow leaves two pad records behind - the set
            // pad's and the confirm pad's stacked above it. #433's
            // count-driven loop never terminated: popBackStack() only
            // enqueues, backStackEntryCount cannot move until the looper
            // runs again, and the loop stacked pending actions until the
            // heap gave out. One named, inclusive pop is asynchronous
            // but position-independent - it closes the set pad's record
            // and everything above it without reading any count.
            parentFragmentManager.popBackStack(
                TAG_PIN_ENTER, FragmentManager.POP_BACK_STACK_INCLUSIVE
            )
        } else {
            Toast.makeText(requireContext(), "Pins are not the same", Toast.LENGTH_SHORT).show()
            dialog.showError()
        }
    }

    private fun removePinCode(pin: String, lockScreenDialog: LockScreenDialog, checkBox: CheckBoxPreference) {
        // #791: one removal check at a time, like unlockBusy and gateBusy.
        if (removeBusy) return
        removeBusy = true
        // #355: disable() re-derives the key (Argon2id) to verify first.
        kdfOverlay.show("Removing pin\u2026")
        val filesDir = requireContext().filesDir
        settingsScope.launch {
            val removed = try {
                withContext(Dispatchers.IO) {
                    val ok = removePinDisabler(pin, filesDir)
                    if (ok) {
                        accessFactory.reset()
                        dojoUtility.store()
                        collectionRepository.sync()
                    }
                    ok
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // #791: a failed write must not crash the settings screen.
                Timber.e(t, "PIN removal failed")
                false
            } finally {
                kdfOverlay.dismiss()
                removeBusy = false
            }
            // #708: same late-result guard as #663 for the Settings gate.
            // A result that arrives after the pad has been dismissed must
            // not dismiss the pad or pop an unrelated back-stack entry.
            // If the fragment is still attached, sync the row from the
            // persisted pinEnabled value so a successful disable cannot
            // leave "User PIN code enabled" on screen.
            if (!isAdded) return@launch
            val current = parentFragmentManager.findFragmentByTag(TAG_PIN_ENTER) as? LockScreenDialog
            if (current !== lockScreenDialog || !lockScreenDialog.isAdded || lockScreenDialog.view == null || lockScreenDialog.isRemoving) {
                checkBox.isChecked = prefsUtil.pinEnabled == true
                return@launch
            }
            if (removed) {
                lockScreenDialog.dismiss()
                checkBox.isChecked = false
                refreshLegacySentinelNotice()
                parentFragmentManager.popBackStack()
            } else if (removalThrottled()) {
                // #791: the wait refused the check, so the PIN was never
                // judged. Show the wait instead of the wrong-PIN cross.
                lockScreenDialog.resetPad(pinRemovalWaitMessage())
            } else {
                lockScreenDialog.showError()
            }
        }
    }

    /** #791: true while the shared wrong-PIN wait refuses PIN checks. */
    private fun removalThrottled(): Boolean =
        PinAttemptThrottle(PrefsPinAttemptStore(prefsUtil)).isLocked()

    private fun pinRemovalWaitMessage(): String {
        val remaining = PinAttemptThrottle(PrefsPinAttemptStore(prefsUtil)).remainingLockoutMs()
        val seconds = (remaining + 999L) / 1000L
        return getString(R.string.pin_throttled, seconds)
    }

    private fun setPinCode(pin: String, it: CheckBoxPreference) {
        // #355: enable() derives the PIN wrap key (Argon2id).
        kdfOverlay.show("Saving pin\u2026")
        val filesDir = requireContext().filesDir
        val legacySentinel = requireContext().openLegacySentinelDat()
        settingsScope.launch {
            val enabled = try {
                withContext(Dispatchers.IO) {
                    enablePinOnKeylessInstall(
                        PinVault(prefsUtil),
                        pin,
                        appWalletPayloads(filesDir),
                        legacySentinel,
                    )
                    dojoUtility.store()
                    collectionRepository.sync()
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            kdfOverlay.dismiss()
            if (enabled) {
                it.isChecked = true
                prefsUtil.pinEnabled = true
                refreshPinSealSummary()
                refreshLegacySentinelNotice()
                if (PrefsPinMaterialStore(prefsUtil).isWrapUnsealed()) {
                    Toast.makeText(context, R.string.pin_unsealed_warning, Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(context, "Could not save PIN", Toast.LENGTH_LONG).show()
            }
        }
    }


    private fun export() {
        fun makeExportPayload(copyToClipBoard: Boolean) {
            settingsScope.launch(Dispatchers.IO) {
                val payload = try {
                    ExportImportUtil().makePayload()
                } catch (e: CollectionsNotLoadedException) {
                    // #289: do not offer a password for an empty snapshot.
                    Timber.e(e, "export refused: collections not loaded")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            "Backup not created. Unlock the wallet and try again.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
                val payloadText = payload.toString()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    (activity as SentinelActivity).alertWithInput(labelEditText = "Password",
                            buttonLabel = "Encrypt",
                            maskInput = true,
                            maxLen = 128,
                            label = "Add payload password", onConfirm = { password ->
                        // #48: an empty password IS a valid AES key input, so
                        // export would silently produce a backup that import
                        // refuses (line-93 guard). Reject at the source.
                        if (password.isBlank()) {
                            Toast.makeText(
                                context,
                                "Password cannot be empty - backup not created",
                                Toast.LENGTH_LONG
                            ).show()
                            return@alertWithInput
                        }
                        settingsScope.launch {
                            // #355: the Argon2id encrypt is the app's longest
                            // wait; both exits below dismiss the overlay.
                            kdfOverlay.show("Encrypting backup\u2026")
                            val payloadEncrypted = try {
                                withContext(Dispatchers.IO) {
                                    ExportImportUtil().encryptBackup(payloadText, password)
                                }
                            } catch (e: Exception) {
                                kdfOverlay.dismiss()
                                Toast.makeText(context, "Could not create backup", Toast.LENGTH_LONG).show()
                                return@launch
                            }
                            kdfOverlay.dismiss()
                            exportedBackUp = payloadEncrypted
                            if (copyToClipBoard) {
                                val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
                                val clipData = ClipData
                                        .newPlainText("Sentinel BackUp", payloadEncrypted)
                                if (cm != null) {
                                    cm.setPrimaryClip(clipData)
                                    Toast.makeText(context, getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
                                }
                                view?.let { it1 -> (activity as SentinelActivity).showFloatingSnackBar(it1, getString(R.string.copied_to_clipboard)) }
                            } else {
                                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                                intent.addCategory(Intent.CATEGORY_OPENABLE)
                                intent.type = "text/plain"
                                val current = Calendar.getInstance().time
                                val formatter = SimpleDateFormat("dd-MM-yyyy", Locale.getDefault())
                                // #404: the envelope just built carries the
                                // network when the keychain is unanimous; put
                                // that word in the file name. Mixed or empty
                                // wallets keep today's name - the envelope is
                                // the single verdict, never a second one.
                                val declaredNetwork = JSONObject(payloadEncrypted).optString("network", "")
                                val networkWord = if (declaredNetwork.isEmpty()) "" else "_$declaredNetwork"
                                intent.putExtra(Intent.EXTRA_TITLE, "sentinel_backup${networkWord}_${formatter.format(current)}.txt")
                                startDocumentPickerForResult(intent, REQ_CODE_WRITE_BACKUP)
                            }
                        }
                    })
                }
            }
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.choose_export_opt))
            .setMessage("The backup includes collections, settings, and any Dojo pairing. You will choose a password to encrypt it.")
            .setPositiveButton("Save to file") { _, _ ->
                makeExportPayload(false)
            }
            .setNeutralButton("Copy to clipboard") { _, _ ->
                makeExportPayload(true)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()

    }

    /**
     * BIP-329 label import: pick a .jsonl file via SAF, merge into the
     * label tables (network-scoped), then report the counts.
     */
    private fun importLabels() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        // .jsonl has no reliably-registered MIME type across providers,
        // so accept anything and filter with EXTRA_MIME_TYPES.
        intent.type = "*/*"
        intent.putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream")
        )
        startDocumentPickerForResult(intent, REQ_CODE_IMPORT_LABELS)
    }

    private fun exportLabels() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "application/octet-stream"
        intent.putExtra(Intent.EXTRA_TITLE, "labels.jsonl")
        startDocumentPickerForResult(intent, REQ_CODE_EXPORT_LABELS)
    }

    private fun importLabelsFrom(uri: Uri) {
        settingsScope.launch {
            try {
                val result: ImportResult = withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openInputStream(uri)!!.use { input ->
                        val text = ImportLimits.readBoundedText(input, ImportLimits.LABELS_MAX_BYTES)
                        bip329Importer.import(BufferedReader(StringReader(text)))
                    }
                }
                MaterialAlertDialogBuilder(requireContext())
                        .setTitle("Labels imported")
                        .setMessage(
                                "Imported: ${result.imported}\n" +
                                        "Updated: ${result.updated}\n" +
                                        "Skipped: ${result.skipped}"
                        )
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
            } catch (ex: Exception) {
                (activity as AppCompatActivity).showFloatingSnackBar(
                        parent_view = requireView(),
                        text = ImportLimits.labelImportFailureText(ex)
                )
            }
        }
    }

    private fun showImportLabelsScanner() {
        val sheet = ImportLabelsScanBottomSheet()
        sheet.setOnLabelsDecodedListener { decoded -> importLabelsFromQr(decoded) }
        sheet.show(requireActivity().supportFragmentManager, sheet.tag)
    }

    private fun importLabelsFromQr(decoded: String) {
        settingsScope.launch {
            try {
                val result: ImportResult = withContext(Dispatchers.IO) {
                    ImportLimits.requireTextWithin(decoded, ImportLimits.LABELS_MAX_BYTES)
                    bip329Importer.import(BufferedReader(StringReader(decoded)))
                }
                MaterialAlertDialogBuilder(requireContext())
                        .setTitle("Labels imported")
                        .setMessage(
                                "Imported: " + result.imported + "\n" +
                                        "Updated: " + result.updated + "\n" +
                                        "Skipped: " + result.skipped
                        )
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
            } catch (ex: Exception) {
                (activity as AppCompatActivity).showFloatingSnackBar(
                        parent_view = requireView(),
                        text = ImportLimits.labelImportFailureText(ex)
                )
            }
        }
    }

    private fun exportLabelsTo(uri: Uri) {
        settingsScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openOutputStream(uri)!!.use { output ->
                        bip329Exporter.export(PrintWriter(output))
                    }
                }
                (activity as AppCompatActivity).showFloatingSnackBar(
                        parent_view = requireView(),
                        text = "Labels exported"
                )
            } catch (ex: Exception) {
                (activity as AppCompatActivity).showFloatingSnackBar(
                        parent_view = requireView(),
                        text = "Label export failed : $ex"
                )
            }
        }
    }

    override fun onDestroy() {
        settingsScope.cancel()
        kdfOverlay.dismiss()
        super.onDestroy()
    }


    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CODE_IMPORT_LABELS) {
            if (resultCode == Activity.RESULT_OK && data != null && data.data != null) {
                importLabelsFrom(data.data!!)
            }
            return
        }
        if (requestCode == REQ_CODE_EXPORT_LABELS) {
            if (resultCode == Activity.RESULT_OK && data != null && data.data != null) {
                exportLabelsTo(data.data!!)
            }
            return
        }
        if (requestCode == REQ_CODE_WRITE_BACKUP) {
            when (resultCode) {
                Activity.RESULT_OK -> if (data != null
                        && data.data != null) {
                    writeInFile(data.data!!)
                    (activity as AppCompatActivity).showFloatingSnackBar(
                            parent_view = requireView(),
                            text = "File written Successfully"
                    )
                }
                Activity.RESULT_CANCELED -> {
                }
            }
        }
    }

    private fun writeInFile(uri: Uri) {
        val outputStream: OutputStream
        try {
            outputStream = requireContext().contentResolver.openOutputStream(uri)!!
            val bw = BufferedWriter(OutputStreamWriter(outputStream))
            bw.write(exportedBackUp)
            bw.flush()
            bw.close()
        } catch (e: IOException) {
            Timber.e("backup-write %s", e.javaClass.simpleName)
        }
    }

    companion object {
        const val REQ_CODE_WRITE_BACKUP = 12
        const val REQ_CODE_IMPORT_LABELS = 13
        const val REQ_CODE_EXPORT_LABELS = 14
        const val TAG_PIN_ENTER = "lock_screen_pin_enter"
        const val TAG_PIN_CONFIRM = "lock_screen_pin_confirm"
        const val REQUEST_KEY_PIN_ENTER = "lock_screen_pin_enter_result"
        const val REQUEST_KEY_PIN_CONFIRM = "lock_screen_pin_confirm_result"
        const val TAG_PIN_GATE = "lock_screen_pin_gate"
        const val REQUEST_KEY_PIN_GATE = "lock_screen_pin_gate_result"
        const val TAG_EXPLORER_OPTIONS = "explorer_options"
        const val HIDE_COUNTDOWN_MS = 5_000L
    }
}

/**
 * #790: summary for the enabled PIN row. [unsealedWarning] replaces the
 * usual text while the stored wrap is not sealed by the device keystore.
 */
internal fun pinEnabledSummary(store: PinMaterialStore, unsealedWarning: String): String =
    if (store.isWrapUnsealed()) unsealedWarning else PIN_ENABLED_SUMMARY

internal const val PIN_ENABLED_SUMMARY = "User PIN code enabled"
