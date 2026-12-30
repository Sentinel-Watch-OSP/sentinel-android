package com.samourai.sentinel.ui

import android.app.Application
import android.content.DialogInterface
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.core.os.bundleOf
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.AtRestSealer
import com.samourai.sentinel.core.access.MemoryPinMaterialStore
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.core.access.PrefsPinMaterialStore
import com.samourai.sentinel.core.access.UnavailableReason
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.LockScreenDialog
import kotlinx.coroutines.cancelChildren
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File

/**
 * #790 on screen: the unlock warning while the PIN wrap is not keystore
 * sealed, and the lock screen kept when the PIN data is missing but the
 * payload files are encrypted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PinSealUiTest {

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.scramblePin = false
        prefs.haptics = false
        clearAccess()
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
            File(app.filesDir, "app_wallet").deleteRecursively()
            clearAccess()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    // Unlock warning

    @Test
    fun `unlock warns with the unsealed text while the wrap is not sealed`() {
        // Robolectric has no AndroidKeyStore, so the real path stores it unsealed.
        PinVault(prefs).enable(PIN)
        val store = PrefsPinMaterialStore(prefs)
        assertTrue(store.isWrapUnsealed())
        ShadowToast.reset()
        assertTrue(warnIfPinWrapUnsealed(app, store))
        assertEquals(app.getString(R.string.pin_unsealed_warning), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `unlock does not warn once the wrap is sealed or with no PIN`() {
        ShadowToast.reset()
        assertFalse(warnIfPinWrapUnsealed(app, MemoryPinMaterialStore()))
        val reversing = object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
            override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
        }
        val sealedStore = MemoryPinMaterialStore()
        PinVault(sealedStore, access, reversing).enable(PIN)
        assertTrue(sealedStore.isWrapSealed())
        assertFalse(warnIfPinWrapUnsealed(app, sealedStore))
        assertEquals(0, ShadowToast.shownToastCount())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `the unsealed warning says the seal is not retroactive and recommends a longer PIN`() {
        val text = app.getString(R.string.pin_unsealed_warning)
        assertTrue(text.contains("not sealed to this device"))
        assertTrue(text.contains("only protects it from then on"))
        assertTrue(text.contains("A longer PIN is recommended"))
        assertFalse(text.contains("\u2014"))
    }

    // Missing PIN data with encrypted payloads

    @Test
    fun `cleared PIN data with encrypted payloads still counts as a configured PIN`() {
        assertFalse(prefs.isPinConfigured())
        writeEncryptedPayload()
        assertTrue(prefs.hasEncryptedPayloads())
        assertTrue(prefs.isPinConfigured())
        // The backup export reflects over properties; the tripwire is not one.
        assertFalse(prefs.export().has("hasEncryptedPayloads"))
    }

    @Test
    fun `the lock screen stays and unlock names the missing PIN data`() {
        writeEncryptedPayload()
        val activity = launch()
        val pad = activity.supportFragmentManager
            .findFragmentByTag(EntryActivity.TAG_UNLOCK_PIN) as LockScreenDialog?
        assertNotNull("the lock screen was skipped", pad?.view)
        assertFalse(activity.isFinishing)

        ShadowToast.reset()
        activity.supportFragmentManager.setFragmentResult(
            EntryActivity.REQUEST_KEY_UNLOCK_PIN,
            bundleOf(LockScreenDialog.RESULT_PIN to "12345"),
        )
        val prompt = pad!!.requireView().findViewById<TextView>(R.id.lockScreenText)
        waitUntil { prompt.text.toString() == PinVault.PIN_DATA_MISSING }
        assertEquals(PinVault.PIN_DATA_MISSING, ShadowToast.getTextOfLatestToast())
        assertFalse(activity.isFinishing)
        assertTrue(access.dataKey == null)
        assertTrue(access.isPinProtected)
    }

    // The unlock warning, through the lock screen (not only the helper)

    @Test
    fun `a correct PIN on the lock screen warns while the wrap is not sealed`() {
        // Robolectric has no AndroidKeyStore, so the wrap is stored unsealed.
        PinVault(prefs).enable(PIN)
        assertTrue(PrefsPinMaterialStore(prefs).isWrapUnsealed())
        clearAccess()
        val activity = launch()
        ShadowToast.reset()
        submitPin(activity, PIN)
        val warning = app.getString(R.string.pin_unsealed_warning)
        // The toast comes before the short delay that precedes navigation,
        // which the paused test looper never runs.
        waitUntil { ShadowToast.getTextOfLatestToast() == warning }
        assertEquals(warning, ShadowToast.getTextOfLatestToast())
    }

    // Cancellation is not an unlock failure

    @Test
    fun `leaving the screen while the unlock runs delivers no verdict`() {
        PinVault(prefs).enable(PIN)
        clearAccess()
        val activity = launch()
        ShadowToast.reset()
        submitPin(activity, PIN)
        // The unlock is now running off the main thread. Cancel it, as
        // leaving the screen does, and let it finish.
        activity.lifecycleScope.coroutineContext.cancelChildren()
        waitUntil { access.dataKey != null }
        repeat(30) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertEquals("a cancelled unlock must not show a failure", 0, ShadowToast.shownToastCount())
    }

    // Recovery from a refusal a retry cannot clear

    @Test
    fun `a refusal that a retry cannot clear offers an erase behind a confirmation that names the data`() {
        writeEncryptedPayload()
        val payload = File(File(app.filesDir, "app_wallet"), "collections.payload")
        val activity = launch()
        submitPin(activity, "12345")
        // The waiting-room overlay is a dialog too; wait for the offer itself.
        waitUntil { shownMessage()?.contains(PinVault.PIN_DATA_MISSING) == true }

        val offer = ShadowDialog.getLatestDialog() as AlertDialog
        val erase = offer.getButton(DialogInterface.BUTTON_NEUTRAL)
        assertEquals(app.getString(R.string.pin_recovery_erase), erase.text.toString())
        assertEquals(app.getString(R.string.pin_recovery_close), offer.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())

        erase.performClick()
        ShadowLooper.idleMainLooper()
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(confirm !== offer)
        assertTrue(confirm.isShowing)
        val confirmText = confirm.findViewById<TextView>(android.R.id.message)!!.text.toString()
        for (named in listOf("collections", "xpubs", "addresses", "Dojo", "tokens", "labels", "settings", "PIN", "cannot be undone")) {
            assertTrue("the confirmation must name \"$named\"", confirmText.contains(named))
        }
        assertFalse(confirmText.contains("\u2014"))

        // Nothing is deleted until the explicit yes; Cancel leaves everything.
        assertTrue(payload.exists())
        confirm.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertTrue(payload.exists())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `only a transient failure is left without an erase offer`() {
        // #791: a throttled attempt is transient too, like TRY_AGAIN.
        val transient = setOf(UnavailableReason.TRY_AGAIN, UnavailableReason.THROTTLED)
        for (reason in UnavailableReason.values()) {
            assertEquals("$reason", reason !in transient, reason.offersErase())
        }
    }

    private fun shownMessage(): String? {
        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog ?: return null
        if (!dialog.isShowing) return null
        return dialog.findViewById<TextView>(android.R.id.message)?.text?.toString()
    }

    private fun submitPin(activity: EntryActivity, pin: String) {
        activity.supportFragmentManager.setFragmentResult(
            EntryActivity.REQUEST_KEY_UNLOCK_PIN,
            bundleOf(LockScreenDialog.RESULT_PIN to pin),
        )
    }

    private fun writeEncryptedPayload() {
        val dir = File(app.filesDir, "app_wallet").also { it.mkdirs() }
        File(dir, "collections.payload").writeText(PayloadCipher.PREFIX + "c3ludGhldGljIGNpcGhlcnRleHQ=")
    }

    private fun launch(): EntryActivity {
        val controller = activities.track(Robolectric.buildActivity(EntryActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out")
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private companion object {
        const val PIN = "19283"
    }
}
