package com.samourai.sentinel.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentTransaction
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.core.access.PrefsPinMaterialStore
import com.samourai.sentinel.core.access.UnlockResult
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.data.db.PostponedMigrationStep
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.data.db.postponeLegacyMigration
import com.samourai.sentinel.data.db.postponedMigrationStep
import com.samourai.sentinel.data.db.shouldContinuePostponedMigration
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.disguise.DisguiseCoordinator
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.settings.eraseWalletData
import com.samourai.sentinel.ui.settings.eraseWalletPayloadFiles
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.KdfProgressOverlay
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.ui.views.PinHandoff
import kotlinx.coroutines.*
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

/**
 * The lock / no-PIN entry. Launchers reach it through the
 * `.ui.MainActivity` activity-alias in the manifest, which keeps the
 * component name existing home-screen icons point at. Open so
 * [TasksEntryActivity] can reuse it with a neutral theme.
 */
open class EntryActivity : AppCompatActivity() {

    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java);
    private val dojoUtil: DojoUtility by inject(DojoUtility::class.java);
    private val accessFactory: AccessFactory by inject(AccessFactory::class.java);
    private val feeRepository: FeeRepository by inject(FeeRepository::class.java);
    private val roomDb: SentinelRoomDb by inject(SentinelRoomDb::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)

    /**
     * Puts the Sentinel icon back and clears the Tasks list and payment
     * notifications before the lock-screen erase, as Settings Erase does.
     * Tests replace it to inject a failing package manager.
     */
    internal var disguiseCoordinatorProvider: () -> DisguiseCoordinator =
        { DisguiseCoordinator.forApp(this, prefsUtil) }

    /** #290: pushed over an expired activity rather than starting a fresh task. */
    private val isRelock: Boolean by lazy { intent?.getBooleanExtra(EXTRA_RELOCK, false) == true }

    private var dontDeleteFile = false;
    private var unlockBusy = false

    /** #355: non-cancelable waiting room for the PIN-unlock KDF run. */
    private val kdfOverlay by lazy { KdfProgressOverlay(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // #220: re-registered on every create. The restored pad posts the
        // pin through REQUEST_KEY_UNLOCK_PIN; the hash it is checked
        // against already lives in prefs. Digits typed before the
        // recreation are gone on purpose.
        supportFragmentManager.setFragmentResultListener(
            REQUEST_KEY_UNLOCK_PIN,
            this
        ) { _, bundle ->
            supportFragmentManager.clearFragmentResult(REQUEST_KEY_UNLOCK_PIN)
            onUnlockPin(pinCharsForUnlock(bundle))
        }
        dontDeleteFile = savedInstanceState?.getBoolean(STATE_MIGRATION_POSTPONED, false) == true
        if (dontDeleteFile && shouldContinuePostponedMigration(
                postponed = true,
                relock = isRelock,
                sessionAdmitted = accessFactory.isSessionAdmitted,
                pinConfigured = prefsUtil.isPinConfigured(),
            )
        ) {
            // The previous screen was destroyed while the old file was
            // being protected. Run that step again, then go home.
            continueAfterPostponedMigration()
            return
        }
        if (prefsUtil.isPinConfigured()) {
            // Recreation restores the pad under TAG_UNLOCK_PIN. Adding
            // another one here is how a font change used to stack two.
            if (supportFragmentManager.findFragmentByTag(TAG_UNLOCK_PIN) == null) {
                val lockScreenDialog = LockScreenDialog.newInstance(
                    message = "Enter pin code",
                    requestKey = REQUEST_KEY_UNLOCK_PIN,
                    purpose = LockScreenDialog.PURPOSE_UNLOCK
                )
                val transaction = supportFragmentManager.beginTransaction()
                transaction.setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                transaction.add(android.R.id.content, lockScreenDialog, TAG_UNLOCK_PIN).commit()
            }
        } else {
             navigate()
        }
    }

    private fun pinCharsForUnlock(bundle: Bundle): CharArray {
        val handed = PinHandoff.take()
        if (handed.isNotEmpty()) return handed
        val legacy = bundle.getString(LockScreenDialog.RESULT_PIN)
        bundle.remove(LockScreenDialog.RESULT_PIN)
        return legacy?.toCharArray() ?: CharArray(0)
    }

    private fun onUnlockPin(pin: CharArray) {
        val dialog = supportFragmentManager.findFragmentByTag(TAG_UNLOCK_PIN) as? LockScreenDialog
        if (!prefsUtil.isPinConfigured() || dialog == null) {
            pin.fill('\u0000')
            dialog?.dismiss()
            return
        }
        if (unlockBusy) {
            pin.fill('\u0000')
            return
        }
        unlockBusy = true
        // #355: the Argon2id wait reads as a frozen app without this.
        kdfOverlay.show("Unlocking\u2026")
        val filesDir = applicationContext.filesDir
        // KDF work stays off the UI thread. A correct PIN also rewrites
        // any payload still in the previous format before navigation.
        lifecycleScope.launch {
            val result = try {
                try {
                    withContext(Dispatchers.IO) {
                        val unlocked = PinVault(prefsUtil).unlock(pin, appWalletPayloads(filesDir))
                        // A postponed sentinel.dat is not one of the payload
                        // files. Encrypt it once the data key is in hand, and keep
                        // it so the migration screen can still import it.
                        if (unlocked == UnlockResult.Success) {
                            // The vault writes the key on the process instance.
                            // The same object Koin injects in the app.
                            val key = AccessFactory.getInstance(null).dataKey
                            if (key != null && key.isNotEmpty()) {
                                if (!applicationContext.openLegacySentinelDat().protect(key)) {
                                    Timber.w("Could not protect the old wallet file")
                                }
                            }
                        }
                        unlocked
                    }
                } catch (e: CancellationException) {
                    // The activity is gone; nothing below may touch its UI.
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Unlock failed")
                    UnlockResult.Unavailable("Could not open saved unlock data. Try again.")
                }
            } finally {
                pin.fill('\u0000')
            }
            // #528: dismiss, the debug line, and every verdict arm sit
            // inside one finally. Busy drops when this screen stays
            // (wrong PIN, unavailable vault, migration, or a throw).
            // A successful unlock that finishes the activity may keep it.
            deliverUnlockResult(
                result = result,
                clearBusy = { unlockBusy = false },
                prepare = {
                    if (BuildConfig.DEBUG) {
                        Timber.d("%s", unlockResultLogLine(result))
                    }
                    // #355: one dismiss before the when covers all three arms.
                    kdfOverlay.dismiss()
                },
                onWrongPin = { dialog.showError() },
                onUnavailable = { message ->
                    // The PIN was never judged. The pad says so in red
                    // and the toast repeats the same words.
                    dialog.resetPad(message)
                    Toast.makeText(this@EntryActivity, message, Toast.LENGTH_LONG).show()
                    // #790: a refusal a retry cannot clear needs a way out.
                    if (result is UnlockResult.Unavailable && result.reason.offersErase()) {
                        showRecoveryDialog(message)
                    }
                },
                onSuccess = {
                    // #790: unlock tried to seal the PIN data; say so if it still could not.
                    warnIfPinWrapUnsealed(this@EntryActivity, PrefsPinMaterialStore(prefsUtil))
                    // #787: the key is installed. Background payload work may
                    // run again. This is before the covered activity resumes.
                    accessFactory.payloadSession.resume()
                    delay(100)
                    dojoUtil.read()
                    navigate()
                },
            )
        }
    }

    /**
     * #790: the saved PIN data cannot be used and a retry will not change
     * that. Names the problem and offers the erase; Close is the default.
     */
    private fun showRecoveryDialog(reason: String) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_recovery_title)
            .setMessage(getString(R.string.pin_recovery_body, reason))
            .setPositiveButton(R.string.pin_recovery_close, null)
            .setNeutralButton(R.string.pin_recovery_erase) { _, _ -> showEraseConfirmDialog() }
            .show()
    }

    /** #790: the confirmation, which names what is deleted. */
    private fun showEraseConfirmDialog() {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_erase_confirm_title)
            .setMessage(R.string.pin_erase_confirm_body)
            .setPositiveButton(R.string.pin_erase_confirm_yes) { _, _ -> eraseFromLockScreen() }
            .setNegativeButton(R.string.pin_erase_confirm_no, null)
            .show()
    }

    /**
     * #790: the Settings erase, run from the lock screen. The Sentinel icon
     * is restored first, then the payload files go and the PIN data after,
     * as in Settings, and then the app starts as a new install.
     */
    private fun eraseFromLockScreen() {
        if (unlockBusy) return
        unlockBusy = true
        kdfOverlay.show("Erasing\u2026")
        val filesDir = applicationContext.filesDir
        val noBackupDir = applicationContext.noBackupFilesDir
        val disguise = disguiseCoordinatorProvider()
        lifecycleScope.launch {
            var erased = false
            var iconRestored = true
            try {
                // As in Settings Erase: the Sentinel icon comes back and the
                // Tasks list and payment notifications go before anything is
                // wiped. If the icon can't be restored nothing is erased, so
                // the user is not left with a hidden, empty app.
                iconRestored = withContext(Dispatchers.IO) { disguise.restoreForErase() }
                if (iconRestored) {
                    withContext(Dispatchers.IO) {
                        eraseWalletData(
                            payloadFilesDir = filesDir,
                            noBackupDir = noBackupDir,
                            prefsUtil = prefsUtil,
                            erasePayloadFiles = { eraseWalletPayloadFiles(filesDir) },
                            legacySentinel = applicationContext.openLegacySentinelDat(),
                            eraseStoredRows = {
                                // A database that cannot be opened holds nothing
                                // readable; the rest of the erase must still run.
                                try {
                                    roomDb.eraseStoredRows()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.w("Erase: could not clear the stored rows: %s", e.javaClass.simpleName)
                                }
                            },
                            clearDojo = { dojoUtil.clearDojo() },
                            resetCollections = {
                                collectionRepository.reset()
                                UtxoMetaUtil.clearAll()
                            },
                        )
                    }
                    erased = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Erase from the lock screen failed")
            } finally {
                kdfOverlay.dismiss()
                unlockBusy = false
            }
            if (erased) {
                Toast.makeText(this@EntryActivity, R.string.pin_erase_done, Toast.LENGTH_LONG).show()
                navigate()
            } else if (!iconRestored) {
                Toast.makeText(this@EntryActivity, R.string.erase_icon_failed, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@EntryActivity, "Could not erase wallet data. Try again.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * @return true when Home is started and this activity finishes.
     * False when a migration is still in front: this screen stays,
     * so the unlock latch must drop.
     */
    private fun navigate(): Boolean {
        if (isRelock && prefsUtil.isPinConfigured()) {
            return finishRelock()
        }
        // #300: the only admit point. PIN success and the no-PIN path
        // both come through here, and they come through here only
        // after the lock (when there is one). Restored activities
        // bounce back until this runs.
        accessFactory.admitSession()

        val leaves = unlockLeavesScreen(
            UnlockResult.Success,
            migrationPending = checkMigration(),
        )
        if (leaves) {
            feeRepository.init()
            startActivity(Intent(this, HomeActivity::class.java).apply {
                // #528: CLEAR_TASK is ignored unless NEW_TASK is set too.
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
            this.overridePendingTransition(R.anim.fade_in, R.anim.fade_out);
            finish()
        } else {
            startActivityForResult(Intent(this, MigrationActivity::class.java), 20)
            this.overridePendingTransition(R.anim.fade_in, R.anim.fade_out);
        }
        return leaves
    }


    /**
     * #290: a re-lock sits on top of the activity that expired, so a
     * correct PIN only restarts the idle window and closes this
     * screen. The session was already admitted this process; the
     * covered activity re-checks the window in its own onResume.
     */
    private fun finishRelock(): Boolean {
        accessFactory.admitSession()
        accessFactory.updatePin()
        // Unlock already resumed the session. A second resume is a no-op
        // for jobs that have nothing left waiting, and it covers an erase
        // that leaves this screen without the PIN success path.
        accessFactory.payloadSession.resume()
        finish()
        return true
    }

    private fun checkMigration(): Boolean {
        if (dontDeleteFile) {
            return false
        }
        // An emptied file (unlink failed, contents wiped) is not waiting.
        return applicationContext.openLegacySentinelDat().isWaiting()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MIGRATION_POSTPONED, dontDeleteFile)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 20) {
            dontDeleteFile = true
            continueAfterPostponedMigration()
        }
    }

    /**
     * #817: protect the old file, then open Home. "In the clear" is only
     * said when the bytes are still plaintext. If this screen is destroyed
     * first, [onCreate] runs the same step again from the saved flag.
     */
    private fun continueAfterPostponedMigration() {
        val key = AccessFactory.getInstance(null).dataKey
        val hadKey = key != null && key.isNotEmpty()
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                postponeLegacyMigration(applicationContext.openLegacySentinelDat(), key)
            }
            when (
                postponedMigrationStep(
                    activityUsable = !isFinishing && !isDestroyed,
                    hadKey = hadKey,
                    outcome = outcome,
                )
            ) {
                PostponedMigrationStep.RETRY_ON_NEXT_CREATE -> return@launch
                PostponedMigrationStep.GO_HOME -> navigate()
                PostponedMigrationStep.GO_HOME_STILL_PLAINTEXT -> {
                    Toast.makeText(
                        this@EntryActivity,
                        getString(R.string.legacy_sentinel_still_clear),
                        Toast.LENGTH_LONG,
                    ).show()
                    navigate()
                }
                PostponedMigrationStep.GO_HOME_COULD_NOT_PROTECT -> {
                    Toast.makeText(
                        this@EntryActivity,
                        getString(R.string.legacy_sentinel_could_not_protect),
                        Toast.LENGTH_LONG,
                    ).show()
                    navigate()
                }
            }
        }
    }

    override fun onDestroy() {
        // #355: the unlock launch dies with this scope; the overlay
        // must not outlive the window (rotation mid-KDF leaks it).
        kdfOverlay.dismiss()
        super.onDestroy()
    }

    override fun onBackPressed() {
        MaterialAlertDialogBuilder(this)
                .setTitle(resources.getString(R.string.confirm_exit))
                .setMessage(resources.getString(R.string.ask_you_sure_exit))
                .setNegativeButton(resources.getString(R.string.no)) { _, _ ->
                }
                .setPositiveButton(resources.getString(R.string.yes)) { _, _ ->
                    // #528: closing only this activity would uncover
                    // whatever this PIN screen was stacked on. Removing
                    // the task exits to the launcher and leaves Recents empty.
                    finishAndRemoveTask()
                }
                .show()
    }

    companion object {
        const val EXTRA_RELOCK = "com.samourai.sentinel.extra.RELOCK"

        /** No CLEAR_TASK: the expired activity stays underneath, covered. */
        internal fun relockIntent(context: Context): Intent =
            Intent(context, EntryActivity::class.java).putExtra(EXTRA_RELOCK, true)

        const val TAG_UNLOCK_PIN = "lock_screen_unlock"
        const val REQUEST_KEY_UNLOCK_PIN = "lock_screen_unlock_result"
        const val STATE_MIGRATION_POSTPONED = "com.samourai.sentinel.state.MIGRATION_POSTPONED"
    }
}