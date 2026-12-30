package com.samourai.sentinel.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #696: unlocked payment notifications must mask the amount in street
 * mode, and the lock-screen public line must never carry an amount.
 */
class PaymentNotificationPrivacyTest {

    private val formattedAmount = "1.23456789 BTC"

    @Test
    fun streetModeMasksTheUnlockedAmount() {
        val text = PaymentNotificationPrivacy.privateText(formattedAmount, streetMode = true)
        assertEquals("Amount ${BalanceDisplayFormatter.MASKED_TEXT}", text)
        assertFalse(text.contains(formattedAmount))
        assertFalse(text.any { it.isDigit() })
    }

    @Test
    fun streetModeOffKeepsTheExistingAmount() {
        assertEquals(
            "Amount $formattedAmount",
            PaymentNotificationPrivacy.privateText(formattedAmount, streetMode = false)
        )
    }

    @Test
    fun lockScreenTextNeverIncludesAnAmount() {
        val text = PaymentNotificationPrivacy.publicText()
        assertEquals(PaymentNotificationPrivacy.TITLE, text)
        assertFalse(text.contains("Amount"))
        assertFalse(text.any { it.isDigit() })
        assertTrue(text.isNotBlank())
    }
}
