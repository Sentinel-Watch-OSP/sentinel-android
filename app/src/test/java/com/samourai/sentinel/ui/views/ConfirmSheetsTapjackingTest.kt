package com.samourai.sentinel.ui.views

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #565, JVM side: the destructive confirms, the PIN pads, and the
 * money-path confirms refuse obscured taps. Source-shape pins, the
 * same idiom CollectionRowGreyRenderTest uses for its layouts.
 * Runtime dispatch of obscured MotionEvents lives in
 * [ObscuredTouchesTest] and [HideOverlayWindowsTest].
 */
class ConfirmSheetsTapjackingTest {

    @Test
    fun `every confirm arm layout refuses obscured taps`() {
        val confirm = source("app/src/main/res/layout/content_bottom_sheet_confirm.xml")
        val positive = confirm.substringAfter("bottomSheetConfirmPositiveBtn")
            .substringBefore("</com.google.android.material.button.MaterialButton>")
        assertTrue(positive.contains("""android:filterTouchesWhenObscured="true""""))

        val input = source("app/src/main/res/layout/content_bottom_sheet_input.xml")
        val inputPositive = input.substringAfter("bottomSheetConfirmPositiveBtn")
            .substringBefore("</com.google.android.material.button.MaterialButton>")
        assertTrue(inputPositive.contains("""android:filterTouchesWhenObscured="true""""))

        val pairing = source("app/src/main/res/layout/content_pairing_password.xml")
        val decrypt = pairing.substringAfter("pairingPasswordDecryptBtn")
            .substringBefore("</com.google.android.material.button.MaterialButton>")
        assertTrue(decrypt.contains("""android:filterTouchesWhenObscured="true""""))
    }

    @Test
    fun `every pin pad key and the confirm refuse obscured taps`() {
        val keypad = source("app/src/main/res/layout/fragment_keypad_view.xml")
        assertEquals(12, Regex("""android:id="@\+id/t[a-z]+"""").findAll(keypad).count())
        assertEquals(
            12,
            Regex("""android:filterTouchesWhenObscured="true"""").findAll(keypad).count(),
        )
        // L1: the 5-key must keep the same label color as its neighbours.
        val te = keypad.substringAfter("""android:id="@+id/te"""")
            .substringBefore("""android:id="@+id/td"""")
        assertTrue(te.contains("""android:textColor="@color/primary_light""""))
    }

    @Test
    fun `money-path confirm layouts refuse obscured taps`() {
        val cases = listOf(
            "app/src/main/res/layout/content_sweep_preview.xml" to "sweepBtn",
            "app/src/main/res/layout/fragment_broadcast_tx.xml" to "broadCastTransactionBtn",
            "app/src/main/res/layout/layout_broadcast_bottom_sheet.xml" to "broadCastTransactionBtn",
            "app/src/main/res/layout/fragment_broadcast_tx_dialog.xml" to "broadCastTransactionBtn",
            "app/src/main/res/layout/fragment_spend.xml" to "composeBtn",
            "app/src/main/res/layout/activity_import_back_up.xml" to "importStartBtn",
        )
        for ((path, id) in cases) {
            val xml = source(path)
            val after = xml.substringAfter("""android:id="@+id/$id"""")
            val block = after.substringBefore("/>")
            assertTrue("$id in $path", block.contains("""android:filterTouchesWhenObscured="true""""))
        }
    }

    @Test
    fun `the sheet, pre-pair dialog, PIN pad and money-path windows refuse overlay drawing`() {
        val helper = source("app/src/main/java/com/samourai/sentinel/ui/views/HideOverlayWindows.kt")
        assertTrue(helper.contains("setHideOverlayWindows(true)"))
        assertTrue(helper.contains("Build.VERSION.SDK_INT < 31"))
        assertTrue(helper.contains("catch (_: SecurityException)"))
        val hideBody = helper.substringAfter("internal fun Window.hideUntrustedOverlays()")
            .substringBefore("internal fun Window.showUntrustedOverlays()")
        assertFalse(hideBody.contains("checkSelfPermission"))
        assertTrue(helper.contains("acquireHideUntrustedOverlays"))
        assertTrue(helper.contains("releaseHideUntrustedOverlays"))

        val sheets = source("app/src/main/java/com/samourai/sentinel/ui/views/BottomSheetDialogs.kt")
        val onCreateDialog = sheets.substringAfter("override fun onCreateDialog")
            .substringBefore("companion object")
        assertTrue(onCreateDialog.contains("hideUntrustedOverlays()"))
        assertTrue(sheets.contains("positiveButton?.refuseObscuredTouches()"))

        val prePair = source("app/src/main/java/com/samourai/sentinel/ui/dojo/DojoConfigureBottomSheet.kt")
        val prePairHook = prePair.substringAfter("dialog.setCanceledOnTouchOutside(false)")
            .substringBefore("pairingConfirmDialog?.dismiss()")
        assertTrue(prePairHook.contains("hideUntrustedOverlays()"))
        assertTrue(prePairHook.contains("refuseObscuredTouches()"))
        assertTrue(prePairHook.contains("BUTTON_POSITIVE"))
        assertTrue(prePairHook.contains("BUTTON_NEGATIVE"))

        val lock = source("app/src/main/java/com/samourai/sentinel/ui/views/LockScreenDialog.kt")
        assertTrue(lock.contains("acquireHideUntrustedOverlays(this)"))
        assertTrue(lock.contains("releaseHideUntrustedOverlays(this)"))

        val keypad = source("app/src/main/java/com/samourai/sentinel/ui/views/PinEntryView.java")
        assertTrue(keypad.contains("ObscuredTouches.refuse(key)"))

        val manifest = source("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("""android.permission.HIDE_OVERLAY_WINDOWS"""))

        val send = source("app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/SendFragment.kt")
        assertTrue(send.contains("acquireHideUntrustedOverlays(this)"))
        assertTrue(send.contains("composeBtn.refuseObscuredTouches()"))
        assertTrue(send.contains("broadCastTransactionBtn.refuseObscuredTouches()"))
        assertTrue(send.contains("releaseHideUntrustedOverlays(this)"))

        val broadcast = source("app/src/main/java/com/samourai/sentinel/ui/broadcast/BroadcastTx.kt")
        assertTrue(broadcast.contains("acquireHideUntrustedOverlays(this)"))
        assertTrue(broadcast.contains("broadCastTransactionBtn.refuseObscuredTouches()"))

        val importActivity = source("app/src/main/java/com/samourai/sentinel/ui/settings/ImportBackUpActivity.kt")
        assertTrue(importActivity.contains("acquireHideUntrustedOverlays(this)"))
        assertTrue(importActivity.contains("importStartBtn.refuseObscuredTouches()"))

        val sweep = source("app/src/main/java/com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt")
        assertTrue(sweep.contains("sweepBtn.refuseObscuredTouches()"))
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}
