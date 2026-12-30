package com.samourai.sentinel.ui

import android.os.Bundle
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.databinding.ActivityMigrationBinding
import com.samourai.sentinel.ui.dojo.DojoConfigureBottomSheet
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.views.confirm
import com.samourai.sentinel.util.FormatsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.LegacyFailureWord
import com.samourai.sentinel.data.db.LegacyMigrationLeave
import com.samourai.sentinel.data.db.legacyFailureWord
import com.samourai.sentinel.data.db.legacyMigrationLeave
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.data.db.postponeLegacyMigration
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import org.json.JSONObject
import org.koin.java.KoinJavaComponent.inject

class MigrationActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.IO)
    private val publicKeys: ArrayList<PubKeyModel> = arrayListOf()
    /** Keys were added this visit. A retry must not add them again. */
    private var imported = false
    private var leavePromptBusy = false
    private var leaveBusy = false
    /** Sheet or notice that could not be shown because state was already saved. */
    private var pendingLeaveMessage: Int? = null
    private var pendingNotice: Int? = null
    private var dojoPayload: String? = null
    private val collectionRepo: CollectionRepository by inject(CollectionRepository::class.java)
    private val dojoUtil: DojoUtility by inject(DojoUtility::class.java)
    private lateinit var binding: ActivityMigrationBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMigrationBinding.inflate(layoutInflater)
        val view = binding.root
        setContentView(view)

        // Stay does not postpone. Only an explicit Leave does.
        supportFragmentManager.setFragmentResultListener(
            REQUEST_KEY_LEAVE,
            this
        ) { _, bundle ->
            if (bundle.getBoolean(ConfirmBottomSheet.RESULT_CONFIRMED)) {
                finishLeave()
            }
        }

        // The back key reaches this through ComponentActivity.onBackPressed,
        // which forwards to the dispatcher. The same handler covers the
        // lock-screen launch and the Settings launch.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmLeaveUnfinished()
            }
        })

        supportFragmentManager.setFragmentResultListener(
            REQUEST_KEY_DOJO_SETUP,
            this
        ) { _, _ ->
            supportFragmentManager.clearFragmentResult(REQUEST_KEY_DOJO_SETUP)
            if (dojoUtil.isDojoEnabled()) {
                migratePubKeys()
            }
        }

        binding.importBtn.setOnClickListener {
            startMigrating()
        }
        binding.startAsFresh.setOnClickListener {
            confirm(label = "Confirm", message = "This will reset current sentinel database and starts with fresh one", positiveText = "Yes", negativeText = "No") {
                if (it) {
                    lifecycleScope.launch {
                        val removed = try {
                            withContext(Dispatchers.IO) { legacyDat().remove() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            false
                        }
                        if (isFinishing || isDestroyed) return@launch
                        if (removed) {
                            setResult(RESULT_CANCELED)
                            finish()
                        } else {
                            showFloatingSnackBar(
                                binding.startAsFresh,
                                getString(R.string.legacy_sentinel_remove_failed),
                            )
                        }
                    }
                }
            }
        }
        readOldData()
    }

    override fun onResume() {
        super.onResume()
        pendingLeaveMessage?.let { message ->
            pendingLeaveMessage = null
            showLeavePrompt(message)
        }
        pendingNotice?.let { notice ->
            pendingNotice = null
            showLeaveNotice(notice)
        }
    }

    private fun startMigrating() {
        binding.importBtn.isEnabled = false
        binding.startAsFresh.isEnabled = false
        binding.progressBar.isIndeterminate = true
        binding.progressBar.visibility = View.VISIBLE

        if (dojoPayload != null) {
            showDojoDialog()
        } else {
            migratePubKeys()
        }

    }

    private fun showDojoDialog() {
        if (supportFragmentManager.findFragmentByTag(TAG_DOJO_SETUP) != null) return
        val dojoConfigureBottomSheet = DojoConfigureBottomSheet.newInstance(
            requestKey = REQUEST_KEY_DOJO_SETUP,
            cancelable = false,
            pairingScan = true,
        )
        dojoConfigureBottomSheet.setPayload(dojoPayload)
        dojoConfigureBottomSheet.show(supportFragmentManager, TAG_DOJO_SETUP)
    }

    private fun migratePubKeys() {
        CoroutineScope(Dispatchers.Main).launch {
            val removed = withContext(Dispatchers.IO) {
                if (!imported) {
                    val pubKeyCollection = PubKeyCollection(
                            collectionLabel = "Sentinel",
                            pubs = publicKeys,
                            balance = 0,
                    )
                    collectionRepo.addNew(pubKeyCollection)
                    imported = true
                }
                legacyDat().remove()
            }
            binding.progressBar.isIndeterminate = false
            if (!removed) {
                binding.importBtn.isEnabled = true
                binding.startAsFresh.isEnabled = true
                showFloatingSnackBar(
                    binding.importBtn,
                    getString(R.string.legacy_sentinel_remove_failed),
                )
                return@launch
            }
            showFloatingSnackBar(binding.importBtn, text = "Migrated ${publicKeys.size} public keys", actionText = "Ok", actionClick = {
                setResult(RESULT_OK)
                finish()
            })
        }
    }

    private fun legacyDat() = applicationContext.openLegacySentinelDat()

    /**
     * #817: back (and any other dispatcher back) keeps the old file.
     * Ask first. Stay, or dismissing nothing, does not postpone.
     * Import and start fresh remove the file and do not come through here.
     */
    private fun confirmLeaveUnfinished() {
        if (supportFragmentManager.findFragmentByTag(TAG_LEAVE) != null) return
        if (leavePromptBusy) return
        leavePromptBusy = true
        lifecycleScope.launch {
            val choice = withContext(Dispatchers.IO) {
                val access = AccessFactory.getInstance(null)
                val key = access.dataKey
                legacyMigrationLeave(
                    form = legacyDat().readForm(),
                    pinConfigured = access.isPinProtected || (key != null && key.isNotEmpty()),
                    willEncrypt = key != null && key.isNotEmpty(),
                )
            }
            leavePromptBusy = false
            if (isFinishing || isDestroyed) return@launch
            if (supportFragmentManager.findFragmentByTag(TAG_LEAVE) != null) return@launch
            when (choice) {
                LegacyMigrationLeave.NOT_WAITING -> finishLeave()
                LegacyMigrationLeave.REMAINS_IN_CLEAR ->
                    showLeavePrompt(R.string.legacy_sentinel_leave_clear)
                LegacyMigrationLeave.REMAINS_PROTECTED ->
                    showLeavePrompt(R.string.legacy_sentinel_leave_protected)
                LegacyMigrationLeave.REMAINS_UNKNOWN ->
                    showLeavePrompt(R.string.legacy_sentinel_leave_unknown)
                LegacyMigrationLeave.REMAINS_ARMORED_NO_PIN ->
                    showLeavePrompt(R.string.legacy_sentinel_leave_armored_no_pin)
            }
        }
    }

    /** True when a fragment transaction can commit without state loss. */
    private fun canCommitFragment(): Boolean {
        if (isFinishing || isDestroyed) return false
        if (supportFragmentManager.isStateSaved) return false
        return lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun showLeavePrompt(messageRes: Int) {
        if (!canCommitFragment()) {
            pendingLeaveMessage = messageRes
            return
        }
        pendingLeaveMessage = null
        ConfirmBottomSheet.newInstance(
            label = getString(R.string.legacy_sentinel_leave_title),
            message = getString(messageRes),
            positiveText = getString(R.string.legacy_sentinel_leave_anyway),
            negativeText = getString(R.string.legacy_sentinel_leave_stay),
            isCancelable = false,
            requestKey = REQUEST_KEY_LEAVE,
        ).show(supportFragmentManager, TAG_LEAVE)
    }

    private fun showLeaveNotice(messageRes: Int) {
        if (!canCommitFragment()) {
            pendingNotice = messageRes
            return
        }
        pendingNotice = null
        showFloatingSnackBar(binding.startAsFresh, getString(messageRes))
    }

    /**
     * Leave with the file still available for a later import.
     * "In the clear" is only said when the bytes are still plaintext.
     * Unreadable or wrong-key armored bytes get a separate notice, and
     * the screen stays open so the user can retry.
     */
    private fun finishLeave() {
        if (leaveBusy) return
        leaveBusy = true
        val key = AccessFactory.getInstance(null).dataKey
        val promisedProtection = key != null && key.isNotEmpty()
        lifecycleScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    postponeLegacyMigration(legacyDat(), key)
                }
            } catch (e: CancellationException) {
                leaveBusy = false
                throw e
            }
            leaveBusy = false
            if (isFinishing || isDestroyed) return@launch
            when (legacyFailureWord(promisedProtection, outcome)) {
                LegacyFailureWord.STILL_IN_CLEAR -> {
                    showLeaveNotice(R.string.legacy_sentinel_still_clear)
                    return@launch
                }
                LegacyFailureWord.COULD_NOT_PROTECT -> {
                    showLeaveNotice(R.string.legacy_sentinel_could_not_protect)
                    return@launch
                }
                LegacyFailureWord.NONE -> {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }
    }

    private fun readOldData() {

        binding.restoreImg.animate()
                .rotation(-360f)
                .setDuration(1100)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .start()


        val dat = legacyDat()

        scope.launch {
            try {
                val payload = dat.readPlain(AccessFactory.getInstance(null).dataKey)
                // #555: sentinel.dat is untrusted stored input; SafeJson
                // caps depth and value count before org.json runs.
                val json = SafeJson.parseObject(
                    payload,
                    JsonSource.LOCAL,
                    maxChars = SafeJson.LOCAL_BACKUP_MAX_BYTES,
                )

                if (json.has("xpubs")) {
                    val xpubs = json.getJSONArray("xpubs")
                    repeat(xpubs.length()) {
                        val xpubObject = xpubs.getJSONObject(it)
                        xpubObject.keys().forEach { key ->
                            val type = validate(key)
                            if (type == AddressTypes.BIP44) {
                                val pubKeyModel = PubKeyModel(
                                    pubKey = key,
                                        label = xpubObject.getString(key), type = AddressTypes.BIP44)
                                publicKeys.add(pubKeyModel)
                            }
                        }
                    }
                }

                if (json.has("bip49")) {
                    val xpubs = json.getJSONArray("bip49")
                    repeat(xpubs.length()) {
                        val xpubObject = xpubs.getJSONObject(it)
                        xpubObject.keys().forEach { key ->
                            val type = validate(key)
                            if (type == AddressTypes.BIP49) {
                                val pubKeyModel = PubKeyModel(
                                    pubKey = key,
                                        label = xpubObject.getString(key), type = AddressTypes.BIP49)
                                publicKeys.add(pubKeyModel)
                            }
                        }
                    }
                }

                if (json.has("bip84")) {
                    val xpubs = json.getJSONArray("bip84")
                    repeat(xpubs.length()) {
                        val xpubObject = xpubs.getJSONObject(it)
                        xpubObject.keys().forEach { key ->
                            val type = validate(key)
                            if (type == AddressTypes.BIP84) {
                                val pubKeyModel = PubKeyModel(
                                    pubKey = key,
                                        label = xpubObject.getString(key), type = AddressTypes.BIP84)
                                publicKeys.add(pubKeyModel)
                            }
                        }
                    }
                }

                if (json.has("legacy")) {
                    val xpubs = json.getJSONArray("legacy")
                    repeat(xpubs.length()) {
                        val xpubObject = xpubs.getJSONObject(it)
                        xpubObject.keys().forEach { key ->
                            val type = validate(key)
                            if (type == AddressTypes.ADDRESS) {
                                val pubKeyModel = PubKeyModel(
                                    pubKey = key,
                                        label = xpubObject.getString(key), type = AddressTypes.ADDRESS)
                                publicKeys.add(pubKeyModel)
                            }
                        }
                    }
                }

                if (json.has("dojo")) {
                    if (dojoUtil.validate(json.getString("dojo"))) {
                        dojoPayload = SafeJson
                            .parseObject(json.getString("dojo"), JsonSource.LOCAL).toString()
                    }
                }

            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // The exception text can carry parser or file detail; show
                // one fixed message instead.
                withContext(Dispatchers.Main) {
                    showFloatingSnackBar(
                        binding.startAsFresh,
                        getString(R.string.invalid_payload),
                    )
                }
            }
        }

    }


    private fun validate(code: String): AddressTypes? {

        var payload = code

        if (code.startsWith("BITCOIN:")) {
            payload = code.substring(8)

        }
        if (code.startsWith("bitcoin:")) {
            payload = code.substring(8)
        }
        if (code.startsWith("bitcointestnet:")) {
            payload = code.substring(15)
        }
        if (code.contains("?")) {
            payload = code.substring(0, code.indexOf("?"))
        }
        if (code.contains("?")) {
            payload = code.substring(0, code.indexOf("?"))
        }

        var type = AddressTypes.ADDRESS

        if (code.startsWith("xpub") || code.startsWith("tpub")) {
            type = AddressTypes.BIP44
        } else if (code.startsWith("ypub") || code.startsWith("upub")) {
            type = AddressTypes.BIP49
        } else if (code.startsWith("zpub") || code.startsWith("vpub")) {
            type = AddressTypes.BIP84
        }

        return if (type == AddressTypes.ADDRESS) {
            FormatsUtil.isValidBitcoinAddress(code)
            null
        } else {
            if (FormatsUtil.isValidXpub(code)) {
                type
            } else {
                null
            }
        }
    }

    companion object {
        const val TAG_DOJO_SETUP = "migration_dojo_setup_sheet"
        const val REQUEST_KEY_DOJO_SETUP = "migration_dojo_setup_result"
        const val TAG_LEAVE = "migration_leave_unfinished"
        const val REQUEST_KEY_LEAVE = "migration_leave_unfinished_result"
    }
}