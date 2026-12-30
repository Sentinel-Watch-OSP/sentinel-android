package com.samourai.sentinel.test

import android.view.View
import android.widget.Button
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.views.LockScreenDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull

/**
 * Types [pin] on a showing lock pad and presses its confirm button.
 * The digits are the keypad labels, so a scrambled pad still works.
 */
fun confirmPinOnPad(pad: LockScreenDialog, pin: String) {
    val root = pad.requireView()
    for (digit in pin) {
        val key = digitKey(root, digit)
        assertNotNull("pad has no key labeled $digit", key)
        key!!.performClick()
    }
    val confirm = root.findViewById<View>(R.id.tconfirm)
    assertNotNull("pad has no confirm button", confirm)
    assertEquals("confirm stays hidden until the PIN is long enough", View.VISIBLE, confirm.visibility)
    confirm.performClick()
}

private fun digitKey(root: View, digit: Char): Button? {
    val ids = intArrayOf(
        R.id.ta, R.id.tb, R.id.tc, R.id.td, R.id.te,
        R.id.tf, R.id.tg, R.id.th, R.id.ti, R.id.tj,
    )
    for (id in ids) {
        val button = root.findViewById<Button>(id) ?: continue
        if (button.text?.toString() == digit.toString()) return button
    }
    return null
}
