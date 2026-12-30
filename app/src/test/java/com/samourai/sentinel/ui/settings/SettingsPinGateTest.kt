package com.samourai.sentinel.ui.settings

import android.app.Application
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.os.Looper
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import android.widget.Button
import android.widget.ImageButton
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.AtRestSealer
import com.samourai.sentinel.core.access.NoAtRestSealer
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.core.access.PrefsPinMaterialStore
import com.samourai.sentinel.core.access.SealUnavailableException
import com.samourai.sentinel.core.access.UnlockResult
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertNull
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.ui.views.PinHandoff
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.util.Hash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.security.MessageDigest
import java.util.ArrayDeque
import java.nio.charset.StandardCharsets

/**
 * #288 / #331: Export and Erase must ask for the PIN when one is
 * configured. After #317 the PIN lives in PinVault key material and
 * pinHash is blank, so the gate has to follow isPinConfigured() and
 * PinVault.unlock, not pinHash alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsPinGateTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var controller: ActivityController<SettingsActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        access.admitSession()
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { ExplorerRepository() }
                    single { Bip329Importer(db) }
                    single { Bip329Exporter(db.utxoLabelDao(), db.labelEntryDao()) }
                }
            )
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (this::db.isInitialized) db.close()
        if (this::prefs.isInitialized) {
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
        }
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        PinHandoff.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `export and erase prompt when the PIN is only in PinVault storage`() {
        storePinInVault()
        assertTrue(prefs.pinHash.isNullOrBlank())
        assertFalse(prefs.pinKeyMaterial.isNullOrBlank())

        val settings = openSettings()
        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        assertFalse(exportChooserVisible(settings))

        closeActivity()
        val again = openSettings()
        clickPref(again, "clear")
        assertTrue(gatePadVisible(again))
        assertFalse(eraseConfirmVisible(again))
    }

    @Test
    fun `the right PIN runs export once and a wrong PIN shows the error without running it`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))

        enterGatePin(settings, WRONG_PIN)
        waitUntil("incorrect PIN is shown") { incorrectPinShown(settings) }
        assertTrue(gatePadVisible(settings))
        assertFalse(exportChooserVisible(settings))
        assertFalse(eraseConfirmVisible(settings))

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export options appear") { exportChooserVisible(settings) }
        assertFalse(gatePadVisible(settings))

        val shown = showingDialogCount()
        replayGateResult(settings, RIGHT_PIN)
        idle()
        assertEquals("replay must not run export again", shown, showingDialogCount())
        assertTrue(exportChooserVisible(settings))
    }

    @Test
    fun `the right PIN runs erase once and a wrong PIN does not`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "clear")
        assertTrue(gatePadVisible(settings))

        enterGatePin(settings, WRONG_PIN)
        waitUntil("incorrect PIN is shown") { incorrectPinShown(settings) }
        assertFalse(eraseConfirmVisible(settings))

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("erase confirmation appears") { eraseConfirmVisible(settings) }
        assertFalse(gatePadVisible(settings))

        val shown = confirmSheetCount(settings)
        replayGateResult(settings, RIGHT_PIN)
        idle()
        assertEquals("replay must not run erase again", shown, confirmSheetCount(settings))
        assertTrue(eraseConfirmVisible(settings))
    }

    @Test
    fun `with no PIN configured export and erase run directly`() {
        assertFalse(prefs.isPinConfigured())
        val settings = openSettings()
        clickPref(settings, "export")
        assertFalse(gatePadVisible(settings))
        assertTrue(exportChooserVisible(settings))

        closeActivity()
        ShadowDialog.reset()
        val again = openSettings()
        clickPref(again, "clear")
        assertFalse(gatePadVisible(again))
        assertTrue(eraseConfirmVisible(again))
    }

    @Test
    fun `a legacy pinHash still prompts`() {
        storeLegacyPinHash()
        assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
        assertFalse(prefs.pinHash.isNullOrBlank())

        val settings = openSettings()
        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        assertFalse(exportChooserVisible(settings))

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export options appear") { exportChooserVisible(settings) }
        assertFalse(gatePadVisible(settings))
    }

    @Test
    fun `unavailable vault material shows PIN unavailable and denies export and erase`() {
        storePinInVault()
        prefs.pinKeyMaterial = "not-valid-json"

        val settings = openSettings()
        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("PIN unavailable is shown for export") { pinUnavailableShown(settings) }
        assertTrue(gatePadVisible(settings))
        assertFalse(incorrectPinShown(settings))
        assertFalse(exportChooserVisible(settings))

        closeActivity()
        ShadowDialog.reset()
        val again = openSettings()
        clickPref(again, "clear")
        assertTrue(gatePadVisible(again))
        enterGatePin(again, RIGHT_PIN)
        waitUntil("PIN unavailable is shown for erase") { pinUnavailableShown(again) }
        assertTrue(gatePadVisible(again))
        assertFalse(incorrectPinShown(again))
        assertFalse(eraseConfirmVisible(again))

        var keyLost = false
        val keystoreSealer = object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
            override fun open(sealed: ByteArray): ByteArray {
                if (keyLost) throw SealUnavailableException()
                return sealed.copyOf()
            }
        }
        val sealedStore = com.samourai.sentinel.core.access.MemoryPinMaterialStore()
        PinVault(sealedStore, access, keystoreSealer).enable(RIGHT_PIN)
        keyLost = true
        assertTrue(PinVault(sealedStore, access, keystoreSealer).verify(RIGHT_PIN) is UnlockResult.Unavailable)
    }

    @Test
    fun `cleared PIN data with encrypted payloads keeps the export and erase gates`() {
        storePinInVault()
        SentinelCollectionStore().getCollectionStore().writeToFile("""{"collections":[]}""")
        assertTrue(SentinelCollectionStore().getCollectionStore().file.readText().startsWith("sentinel-gcm-v1:"))
        // The PIN data is cleared; the encrypted payload stays.
        prefs.pinKeyMaterial = ""
        prefs.pinHash = ""
        access.clearDataKey()
        assertTrue(prefs.isPinConfigured())

        val settings = openSettings()
        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        assertFalse(exportChooserVisible(settings))
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("the missing PIN data is named") { gatePrompt(settings) == PinVault.PIN_DATA_MISSING }
        assertFalse(exportChooserVisible(settings))

        closeActivity()
        ShadowDialog.reset()
        val again = openSettings()
        clickPref(again, "clear")
        assertTrue(gatePadVisible(again))
        enterGatePin(again, "00000")
        waitUntil("the missing PIN data is named") { gatePrompt(again) == PinVault.PIN_DATA_MISSING }
        assertFalse(eraseConfirmVisible(again))
    }

    @Test
    fun `PIN row warns while the stored wrap is not keystore sealed`() {
        // Robolectric has no AndroidKeyStore: the real deviceDefault() path
        // reports it unavailable and the wrap is stored unsealed.
        storePinInVault()
        assertTrue(PrefsPinMaterialStore(prefs).isWrapUnsealed())
        val settings = openSettings()
        val row = settingsFragment(settings).findPreference<CheckBoxPreference>("pinEnabled")!!
        assertTrue(row.isChecked)
        assertEquals(settings.getString(R.string.pin_unsealed_warning), row.summaryOn.toString())

        // Once the wrap is sealed the usual text comes back.
        val keystoreSealer = object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
            override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
        }
        PinVault(PrefsPinMaterialStore(prefs), access, keystoreSealer).enable(RIGHT_PIN)
        assertTrue(PrefsPinMaterialStore(prefs).isWrapSealed())
        val again = openSettings()
        val sealedRow = settingsFragment(again).findPreference<CheckBoxPreference>("pinEnabled")!!
        assertEquals(PIN_ENABLED_SUMMARY, sealedRow.summaryOn.toString())
    }

    @Test
    fun `double tapping the check button shows the overlay and ignores the second submit`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        fragment.gatePinVerifier = { _ ->
            calls.incrementAndGet()
            entered.countDown()
            assertTrue("verifier latch timed out", release.await(10, TimeUnit.SECONDS))
            UnlockResult.Success
        }

        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        val pad = gatePad(settings)!!
        val padView = pad.requireView()
        val digit = padView.findViewById<Button>(R.id.ta)
        val confirm = padView.findViewById<ImageButton>(R.id.tconfirm)
        repeat(5) { digit.performClick() }
        assertEquals(View.VISIBLE, confirm.visibility)

        confirm.performClick()
        idle()
        assertTrue("first verify did not start", entered.await(5, TimeUnit.SECONDS))
        idle()
        assertTrue("overlay must cover the pad while checking", kdfOverlayVisible())

        confirm.performClick()
        enterGatePin(settings, RIGHT_PIN)
        assertEquals("second submit must be ignored while busy", 1, calls.get())
        assertFalse(exportChooserVisible(settings))

        release.countDown()
        waitUntil("export options appear after first check completes") { exportChooserVisible(settings) }
        assertEquals(1, calls.get())
        assertEquals(1, showingDialogs().count { "Choose Export" in dialogText(it) || "Save to file" in dialogText(it) })
        assertFalse("overlay must dismiss once check completes", kdfOverlayVisible())
    }

    @Test
    fun `gate uses check-only verify with no side effects in PinVault or legacy mode`() {
        // Legacy-only pinHash state: verify() must succeed without minting or overwriting dataKey or files.
        storeLegacyPinHash()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        val legacyPayloadFile = File(ApplicationProvider.getApplicationContext<Application>().filesDir, "legacy-gate-check.txt")
        legacyPayloadFile.writeText("legacy-bytes")
        val beforeMtime = legacyPayloadFile.lastModified()
        val beforeHash = prefs.pinHash

        val vault = PinVault(PrefsPinMaterialStore(prefs), access, NoAtRestSealer)
        assertEquals(UnlockResult.WrongPin, vault.verify(WRONG_PIN))
        assertEquals(UnlockResult.Success, vault.verify(RIGHT_PIN))
        assertNull("verify must not set dataKey in legacy mode", access.dataKey)
        assertNull("verify must not set access.pin in legacy mode", access.pin)
        assertFalse("verify must not flip pinProtected", access.isPinProtected)
        assertTrue("verify must not write pinKeyMaterial", prefs.pinKeyMaterial.isNullOrBlank())
        assertEquals("verify must keep legacy pinHash", beforeHash, prefs.pinHash)
        assertEquals("legacy-bytes", legacyPayloadFile.readText())
        assertEquals(beforeMtime, legacyPayloadFile.lastModified())

        // Through the settings gate in legacy mode: Export runs, yet legacy pinHash stays un-migrated.
        val settings = openSettings()
        clickPref(settings, "export")
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export options appear in legacy mode") { exportChooserVisible(settings) }
        assertNull(access.dataKey)
        assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
        assertEquals(beforeHash, prefs.pinHash)
        legacyPayloadFile.delete()

        // Modern PinVault state: verify() leaves key material and in-memory key untouched.
        closeActivity()
        ShadowDialog.reset()
        storePinInVault()
        val savedMaterial = prefs.pinKeyMaterial
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        assertEquals(UnlockResult.WrongPin, vault.verify(WRONG_PIN))
        assertEquals(UnlockResult.Success, vault.verify(RIGHT_PIN))
        assertNull(access.dataKey)
        assertNull(access.pin)
        assertFalse(access.isPinProtected)
        assertEquals(savedMaterial, prefs.pinKeyMaterial)

        // Even with an existing in-memory dataKey, legacy verify() must not replace it.
        storeLegacyPinHash()
        val sentinelKey = byteArrayOf(1, 2, 3, 4)
        access.dataKey = sentinelKey
        assertEquals(UnlockResult.Success, vault.verify(RIGHT_PIN))
        assertTrue(sentinelKey.contentEquals(access.dataKey))
        assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
    }

    @Test
    fun `a Throwable from the gate verifier fails closed without crashing and clears the busy latch`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val calls = AtomicInteger(0)
        fragment.gatePinVerifier = { _ ->
            if (calls.incrementAndGet() == 1) {
                throw OutOfMemoryError("simulated check failure")
            }
            UnlockResult.Success
        }

        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("PIN unavailable is shown after throwable") { pinUnavailableShown(settings) }
        assertTrue(gatePadVisible(settings))
        assertFalse(exportChooserVisible(settings))
        assertFalse(kdfOverlayVisible())

        // Busy state must have cleared so a subsequent submit succeeds.
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export options appear after retry") { exportChooserVisible(settings) }
        assertEquals(2, calls.get())
    }

    @Test
    fun `CancellationException from the gate verifier is rethrown and clears the busy latch and overlay`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val calls = AtomicInteger(0)
        fragment.gatePinVerifier = { _ ->
            if (calls.incrementAndGet() == 1) {
                throw CancellationException("simulated cancel")
            }
            UnlockResult.Success
        }

        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("overlay dismisses after cancellation") { !kdfOverlayVisible() }
        assertTrue(gatePadVisible(settings))
        assertFalse(pinUnavailableShown(settings))
        assertFalse(incorrectPinShown(settings))
        assertFalse(exportChooserVisible(settings))

        // Busy latch was cleared in finally, so a second attempt can run.
        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export options appear after cancellation clears busy") { exportChooserVisible(settings) }
        assertEquals(2, calls.get())
    }

    @Test
    fun `dismissing the pad mid-check prevents the gated action even after a right PIN`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fragment.gatePinVerifier = { _ ->
            entered.countDown()
            assertTrue("verifier latch timed out", release.await(10, TimeUnit.SECONDS))
            UnlockResult.Success
        }

        clickPref(settings, "export")
        assertTrue(gatePadVisible(settings))
        val pad = gatePad(settings)!!

        enterGatePin(settings, RIGHT_PIN)
        assertTrue("verifier did not start", entered.await(5, TimeUnit.SECONDS))

        // Dismiss the pad in code while the background check is still running.
        pad.dismiss()
        idle()
        assertFalse(gatePadVisible(settings))

        release.countDown()
        idle()
        waitUntil("overlay dismisses after check finishes") { !kdfOverlayVisible() }
        assertFalse("gated action must not run after pad dismissal", exportChooserVisible(settings))
    }

    @Test
    fun `legacy pinHash is ignored once PinVault material exists`() {
        storePinInVault()
        // Plant a matching legacy hash for WRONG_PIN alongside valid PinVault material for RIGHT_PIN.
        val digest = MessageDigest.getInstance("SHA-256")
        prefs.pinHash = Hash(digest.digest(WRONG_PIN.toByteArray(StandardCharsets.UTF_8))).toString()
        val vault = PinVault(PrefsPinMaterialStore(prefs), access, NoAtRestSealer)

        assertEquals(UnlockResult.WrongPin, vault.verify(WRONG_PIN))
        assertEquals(UnlockResult.Success, vault.verify(RIGHT_PIN))

        val settings = openSettings()
        clickPref(settings, "export")
        enterGatePin(settings, WRONG_PIN)
        waitUntil("incorrect PIN is shown when PinVault rejects legacy hash PIN") { incorrectPinShown(settings) }
        assertFalse(exportChooserVisible(settings))

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("export opens for the PinVault PIN") { exportChooserVisible(settings) }

        // Corrupt PinVault material must still return Unavailable rather than falling back to pinHash.
        prefs.pinKeyMaterial = "not-valid-json"
        assertTrue(vault.verify(WRONG_PIN) is UnlockResult.Unavailable)
    }

    @Test
    fun `dismissing the remove PIN pad mid-check syncs the row when removal succeeds and does not pop`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val box = pinEnabledPref(settings)
        assertTrue(box.isChecked)
        assertEquals(true, prefs.pinEnabled)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fragment.removePinDisabler = { _, _ ->
            entered.countDown()
            assertTrue("disabler latch timed out", release.await(10, TimeUnit.SECONDS))
            // Mirror a successful PinVault.disable persist: clear the
            // vault material and set pinEnabled = false.
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
            true
        }

        val backStackAfterDismiss = dismissRemovePadDuringDisable(settings, entered, release)

        waitUntil("PIN row syncs to the persisted disabled state") { !box.isChecked }
        assertEquals(false, prefs.pinEnabled)
        assertFalse(prefs.isPinConfigured())
        assertDummyBackStackUntouched(settings, backStackAfterDismiss)
    }

    @Test
    fun `dismissing the remove PIN pad mid-check keeps the row checked when removal fails`() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val box = pinEnabledPref(settings)
        assertTrue(box.isChecked)
        assertEquals(true, prefs.pinEnabled)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fragment.removePinDisabler = { _, _ ->
            entered.countDown()
            assertTrue("disabler latch timed out", release.await(10, TimeUnit.SECONDS))
            false
        }

        val backStackAfterDismiss = dismissRemovePadDuringDisable(settings, entered, release)

        assertTrue("PIN checkbox must stay checked when removal fails", box.isChecked)
        assertEquals(true, prefs.pinEnabled)
        assertTrue(prefs.isPinConfigured())
        assertDummyBackStackUntouched(settings, backStackAfterDismiss)
    }

    @Test
    fun `setting a PIN goes through the set and confirm pads`() {
        val settings = openSettings()
        val box = pinEnabledPref(settings)
        assertFalse(box.isChecked)

        clickPref(settings, "pinEnabled")
        assertTrue(removePadVisible(settings))
        val enter = removePad(settings)!!
        assertEquals(LockScreenDialog.PURPOSE_SET, enter.purpose)
        PinHandoff.clear()
        confirmPinOnPad(enter, RIGHT_PIN)
        idle()
        assertHandoffEmpty()

        val confirm = confirmPad(settings)
        assertNotNull("confirm pad must follow the first PIN", confirm)
        assertEquals(LockScreenDialog.PURPOSE_CONFIRM, confirm!!.purpose)
        confirmPinOnPad(confirm, RIGHT_PIN)
        idle()
        // PinVault.enable writes pinEnabled on the IO thread before the
        // remaining IO work finishes and the Main continuation checks the
        // row, so waiting on the saved prefs alone can return early.
        waitUntil("PIN is saved and the row is checked") {
            prefs.pinEnabled == true && prefs.isPinConfigured() && box.isChecked
        }
        assertTrue(box.isChecked)
        assertHandoffEmpty()
        assertFalse(settings.isFinishing)
    }

    @Test
    fun `the right PIN still removes the PIN when the pad stays showing`() {
        storePinInVault()
        val settings = openSettings()
        val box = pinEnabledPref(settings)
        assertTrue(box.isChecked)

        clickPref(settings, "pinEnabled")
        assertTrue(removePadVisible(settings))

        enterRemovePin(settings, RIGHT_PIN)
        waitUntil("remove PIN pad dismisses after a right PIN") { !removePadVisible(settings) }
        waitUntil("overlay dismisses after remove-PIN succeeds") { !removingPinOverlayVisible() }

        assertFalse("PIN checkbox must uncheck after a successful remove", box.isChecked)
        assertFalse(prefs.isPinConfigured())
        assertFalse(settings.isFinishing)
    }

    private fun storePinInVault() {
        PinVault(prefs).enable(RIGHT_PIN)
        prefs.pinHash = ""
        assertTrue(prefs.isPinConfigured())
        access.updatePin()
    }

    private fun storeLegacyPinHash() {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashed = Hash(digest.digest(RIGHT_PIN.toByteArray(StandardCharsets.UTF_8)))
        prefs.pinHash = hashed.toString()
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = true
        access.updatePin()
    }

    private fun openSettings(): SettingsActivity {
        closeActivity()
        val built = Robolectric.buildActivity(SettingsActivity::class.java)
        built.get().setTheme(R.style.AppThemeV3)
        controller = built.setup()
        idle()
        val activity = controller!!.get()
        assertFalse(activity.isFinishing)
        return activity
    }

    private fun closeActivity() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        idle()
    }

    private fun settingsFragment(activity: SettingsActivity): MainSettingsFragment {
        return activity.supportFragmentManager.fragments
            .filterIsInstance<MainSettingsFragment>()
            .single()
    }

    private fun clickPref(activity: SettingsActivity, key: String) {
        val pref = settingsFragment(activity).findPreference<Preference>(key)
        assertNotNull("missing preference $key", pref)
        pref!!.performClick()
        idle()
    }

    private fun gatePad(activity: SettingsActivity): LockScreenDialog? {
        return activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_GATE) as? LockScreenDialog
    }

    private fun gatePadVisible(activity: SettingsActivity): Boolean {
        val pad = gatePad(activity)
        return pad != null && pad.isAdded && pad.view != null
    }

    private fun dismissRemovePadDuringDisable(
        settings: SettingsActivity,
        entered: CountDownLatch,
        release: CountDownLatch,
    ): Int {
        clickPref(settings, "pinEnabled")
        assertTrue(removePadVisible(settings))
        val pad = removePad(settings)!!

        enterRemovePin(settings, RIGHT_PIN)
        assertTrue("disabler did not start", entered.await(5, TimeUnit.SECONDS))

        // Dismiss the pad in code while the background disable is still running.
        pad.dismiss()
        idle()
        assertFalse(removePadVisible(settings))

        // Plant an unrelated back-stack entry the late result must not pop.
        settings.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, Fragment(), "sentinel-708-dummy")
            .addToBackStack("sentinel-708-dummy")
            .commit()
        idle()
        assertNotNull(settings.supportFragmentManager.findFragmentByTag("sentinel-708-dummy"))
        val backStackAfterDismiss = settings.supportFragmentManager.backStackEntryCount

        release.countDown()
        idle()
        waitUntil("overlay dismisses after remove-PIN check finishes") { !removingPinOverlayVisible() }
        return backStackAfterDismiss
    }

    private fun assertDummyBackStackUntouched(activity: SettingsActivity, expectedCount: Int) {
        assertFalse(activity.isFinishing)
        assertEquals(
            "late result must not pop an unrelated back-stack entry",
            expectedCount,
            activity.supportFragmentManager.backStackEntryCount,
        )
        assertNotNull(activity.supportFragmentManager.findFragmentByTag("sentinel-708-dummy"))
        assertFalse(removePadVisible(activity))
    }

    private fun pinEnabledPref(activity: SettingsActivity): CheckBoxPreference {
        val pref = settingsFragment(activity).findPreference<CheckBoxPreference>("pinEnabled")
        assertNotNull("missing pinEnabled preference", pref)
        return pref!!
    }

    private fun removePad(activity: SettingsActivity): LockScreenDialog? {
        return activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_ENTER) as? LockScreenDialog
    }

    private fun removePadVisible(activity: SettingsActivity): Boolean {
        val pad = removePad(activity)
        return pad != null && pad.isAdded && pad.view != null
    }

    private fun enterRemovePin(activity: SettingsActivity, pin: String) {
        val pad = removePad(activity)
        assertNotNull("the remove pad must be on screen", pad)
        assertEquals(LockScreenDialog.PURPOSE_REMOVE, pad!!.purpose)
        PinHandoff.clear()
        confirmPinOnPad(pad, pin)
        idle()
        assertHandoffEmpty()
    }

    private fun removingPinOverlayVisible(): Boolean =
        showingDialogs().any { "Removing pin" in dialogText(it) }

    private fun enterGatePin(activity: SettingsActivity, pin: String) {
        val pad = gatePad(activity)
        assertNotNull("the gate pad must be on screen", pad)
        assertEquals(LockScreenDialog.PURPOSE_GATE, pad!!.purpose)
        PinHandoff.clear()
        confirmPinOnPad(pad, pin)
        idle()
        assertHandoffEmpty()
    }

    /** A late result with no pad on screen. This does not press the keypad. */
    private fun replayGateResult(activity: SettingsActivity, pin: String) {
        activity.supportFragmentManager.setFragmentResult(
            MainSettingsFragment.REQUEST_KEY_PIN_GATE,
            bundleOf(LockScreenDialog.RESULT_PIN to pin),
        )
        idle()
    }

    private fun assertHandoffEmpty() {
        val left = PinHandoff.take()
        assertEquals("the gate must not leave a PIN in the unlock handoff", 0, left.size)
    }

    private fun confirmPad(activity: SettingsActivity): LockScreenDialog? {
        return activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_CONFIRM) as? LockScreenDialog
    }

    private fun gatePrompt(activity: SettingsActivity): String? {
        val pad = gatePad(activity) ?: return null
        return pad.view?.findViewById<TextView>(R.id.lockScreenText)?.text?.toString()
    }

    private fun pinUnavailableShown(activity: SettingsActivity): Boolean {
        val pad = gatePad(activity) ?: return false
        val prompt = pad.view?.findViewById<TextView>(R.id.lockScreenText) ?: return false
        return prompt.text.toString() == activity.getString(R.string.pin_unavailable)
    }

    private fun kdfOverlayVisible(): Boolean =
        showingDialogs().any { "Checking PIN" in dialogText(it) }

    private fun incorrectPinShown(activity: SettingsActivity): Boolean {
        val pad = gatePad(activity) ?: return false
        val prompt = pad.view?.findViewById<TextView>(R.id.lockScreenText) ?: return false
        return prompt.text.toString() == activity.getString(R.string.pin_incorrect)
    }

    private fun exportChooserVisible(activity: SettingsActivity): Boolean {
        val expected = activity.getString(R.string.choose_export_opt)
        return showingDialogs().any { expected in dialogText(it) || "Save to file" in dialogText(it) }
    }

    private fun eraseConfirmVisible(activity: SettingsActivity): Boolean {
        val sheet = confirmSheet(activity)
        if (sheet?.dialog?.isShowing == true) {
            val text = sheet.view?.let { dialogText(it) }.orEmpty()
            if (text.contains("All collections will be erased") || text.contains("Are you sure?")) {
                return true
            }
        }
        return showingDialogs().any { text ->
            val body = dialogText(text)
            body.contains("All collections will be erased") || body.contains("Are you sure?")
        }
    }

    private fun confirmSheet(activity: SettingsActivity): ConfirmBottomSheet? {
        return activity.supportFragmentManager.fragments.filterIsInstance<ConfirmBottomSheet>().lastOrNull()
    }

    private fun confirmSheetCount(activity: SettingsActivity): Int =
        activity.supportFragmentManager.fragments.count { it is ConfirmBottomSheet && it.isAdded }

    private fun showingDialogs(): List<Dialog> =
        ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun showingDialogCount(): Int = showingDialogs().size

    private fun dialogText(root: Any): String {
        val view: View? = when (root) {
            is Dialog -> root.window?.decorView
            is View -> root
            else -> null
        }
        if (view == null) return ""
        val parts = ArrayList<String>()
        val pending = ArrayDeque<View>()
        pending.add(view)
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (next is TextView) {
                val text = next.text?.toString().orEmpty()
                if (text.isNotEmpty()) parts.add(text)
            }
            if (next is ViewGroup) {
                for (i in 0 until next.childCount) pending.add(next.getChildAt(i))
            }
        }
        return parts.joinToString("\n")
    }

    private fun waitUntil(desc: String, timeoutMs: Long = 20_000, pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!pred()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $desc" }
            idle()
            Thread.sleep(20)
        }
        idle()
    }

    private fun idle() {
        controller?.get()?.supportFragmentManager?.executePendingTransactions()
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        looper.runToEndOfTasks()
    }

    companion object {
        // Obviously fake test values, not a real user PIN.
        private const val RIGHT_PIN = "24680"
        private const val WRONG_PIN = "13579"
    }
}
