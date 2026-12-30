package com.samourai.sentinel.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.LegacyDatForm
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.wallet.crypto.AesGcm
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * #817: back, the leave dialog, and Leave, driven on [MigrationActivity].
 * Stay is the negative button and must not finish the screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationLeaveTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        clearAccess()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            app.getDir("wallet", android.content.Context.MODE_PRIVATE).setWritable(true)
            clearAccess()
        }
    }

    @Test
    fun backThenLeaveWithNoPinKeepsTheFileInTheClear() {
        val file = writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("unencrypted"))
        assertTrue(message.contains("in the clear"))
        assertFalse(message.contains("protected by your PIN"))

        tapLeave(activity)
        waitUntil { activity.isFinishing }
        assertEquals(LegacyDatForm.PLAINTEXT, openLegacySentinelDat(activity).readForm())
        assertTrue(file.readText().contains("Savings"))
    }

    @Test
    fun backThenLeaveWithAPinProtectsTheFile() {
        PinVault(prefs).enable(PIN)
        val file = writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("protected by your PIN"))
        assertFalse(message.contains("in the clear"))
        assertFalse(message.contains("unencrypted"))

        tapLeave(activity)
        waitUntil { activity.isFinishing }
        assertTrue(PayloadCipher.isModern(file.readText()))
        assertEquals(LegacyDatForm.PROTECTED, openLegacySentinelDat(activity).readForm())
    }

    @Test
    fun stayDoesNotLeaveOrEncrypt() {
        PinVault(prefs).enable(PIN)
        val file = writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        val activity = launch()
        activity.onBackPressed()
        waitForLeaveMessage(activity)
        val sheet = leaveSheet(activity)!!
        sheet.requireView().findViewById<View>(R.id.bottomSheetConfirmNegativeBtn).performClick()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.isFinishing)
        assertTrue(file.readText().contains("Savings"))
        assertEquals(LegacyDatForm.PLAINTEXT, openLegacySentinelDat(activity).readForm())
    }

    @Test
    fun leaveStaysOpenWhenEncryptionFails() {
        PinVault(prefs).enable(PIN)
        val file = writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        // The replace needs to create a sibling. A directory that is not
        // writable makes that fail and leaves the plaintext in place.
        assertTrue(file.parentFile!!.setWritable(false))
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("protected by your PIN"))

        tapLeave(activity)
        waitUntil { snackText(activity)?.contains("in the clear") == true }
        assertFalse(activity.isFinishing)
        assertTrue(file.readText().contains("Savings"))
        assertFalse(PayloadCipher.isModern(file.readText()))
    }

    @Test
    fun wrongKeyDoesNotCallTheFileInTheClear() {
        PinVault(prefs).enable(PIN)
        val original = access.dataKey!!.copyOf()
        val file = writeLegacy(PayloadCipher.encrypt("""{"bip84":[]}""", original))
        val other = ByteArray(AesGcm.KEY_LEN) { 9 }
        access.dataKey = other
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("protected by your PIN"))
        tapLeave(activity)
        val notice = waitForSnack(activity, "could not read or protect")
        assertTrue(notice.contains("could not read or protect"))
        assertFalse(notice.contains("in the clear"))
        assertFalse(activity.isFinishing)
        assertTrue(PayloadCipher.isModern(file.readText()))
    }

    @Test
    fun unreadableFileWithAPinDoesNotCallItInTheClear() {
        PinVault(prefs).enable(PIN)
        val file = writeLegacy("not-json")
        assertTrue(file.setReadable(false))
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("could not read"))
        assertFalse(message.contains("in the clear"))
        tapLeave(activity)
        val notice = waitForSnack(activity, "could not read or protect")
        assertTrue(notice.contains("could not read or protect"))
        assertFalse(notice.contains("in the clear"))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun armoredFileWithNoPinSaysItIsProtectedForm() {
        val key = ByteArray(AesGcm.KEY_LEN) { 3 }
        writeLegacy(PayloadCipher.encrypt("""{"bip84":[]}""", key))
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("protected form"))
        assertTrue(message.contains("No PIN is set"))
        assertFalse(message.contains("could not read"))
        assertFalse(message.contains("in the clear"))
    }

    @Test
    fun backAfterStateSaveShowsTheSheetOnceResumed() {
        writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        val controller = activities.track(Robolectric.buildActivity(MigrationActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        // Saved state blocks the fragment commit. Ask through the same
        // method the back key uses, then show the sheet once resumed.
        controller.saveInstanceState(Bundle())
        val ask = MigrationActivity::class.java.getDeclaredMethod("confirmLeaveUnfinished")
        ask.isAccessible = true
        ask.invoke(activity)
        ShadowLooper.idleMainLooper()
        Thread.sleep(50)
        ShadowLooper.idleMainLooper()
        assertEquals(null, leaveSheet(activity))
        assertFalse(activity.isFinishing)
        controller.pause().stop().start().resume()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("unencrypted"))
    }

    @Test
    fun unreadableFileWithNoPinDoesNotClaimPinProtection() {
        val file = writeLegacy("not-json")
        assertTrue(file.setReadable(false))
        val activity = launch()
        activity.onBackPressed()
        val message = waitForLeaveMessage(activity)
        assertTrue(message.contains("could not read"))
        assertFalse(message.contains("protected by your PIN"))
        assertFalse(message.contains("in the clear"))
        assertFalse(message.contains("unencrypted"))
    }

    private fun launch(): MigrationActivity {
        val controller = activities.track(Robolectric.buildActivity(MigrationActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private fun writeLegacy(text: String): File {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val dir = app.getDir("wallet", android.content.Context.MODE_PRIVATE)
        dir.setWritable(true)
        val file = File(dir, "sentinel.dat")
        file.writeText(text)
        return file
    }

    private fun openLegacySentinelDat(activity: MigrationActivity) =
        activity.applicationContext.openLegacySentinelDat()

    private fun leaveSheet(activity: MigrationActivity): ConfirmBottomSheet? =
        activity.supportFragmentManager.findFragmentByTag(MigrationActivity.TAG_LEAVE) as? ConfirmBottomSheet

    private fun waitForLeaveMessage(activity: MigrationActivity): String {
        waitUntil { leaveMessage(activity) != null }
        return leaveMessage(activity)!!
    }

    private fun leaveMessage(activity: MigrationActivity): String? {
        val sheet = leaveSheet(activity) ?: return null
        val view = sheet.view ?: return null
        return view.findViewById<TextView>(R.id.bottomSheetConfirmMessage)?.text?.toString()
    }

    private fun tapLeave(activity: MigrationActivity) {
        val sheet = leaveSheet(activity)!!
        sheet.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        ShadowLooper.idleMainLooper()
    }

    private fun waitForSnack(activity: MigrationActivity, expect: String): String {
        waitUntil { snackText(activity)?.contains(expect) == true }
        return snackText(activity)!!
    }

    private fun snackText(activity: MigrationActivity): String? {
        val root = activity.findViewById<View>(android.R.id.content) ?: return null
        return root.findViewById<TextView>(R.id.mainText)?.text?.toString()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("timed out")
            }
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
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
