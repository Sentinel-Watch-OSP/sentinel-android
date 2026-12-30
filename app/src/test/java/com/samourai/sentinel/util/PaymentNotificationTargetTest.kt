package com.samourai.sentinel.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentNotificationTargetTest {

    @Test
    fun `a payment into exactly one collection opens that collection`() {
        assertEquals("c1", paymentNotificationTarget(listOf("c1")))
        assertEquals("c1", paymentNotificationTarget(setOf("c1")))
    }

    @Test
    fun `a payment into several collections falls back to home`() {
        assertNull(paymentNotificationTarget(listOf("c1", "c2")))
        assertNull(paymentNotificationTarget(listOf("c1", "c2", "c3")))
    }

    @Test
    fun `a payment naming no collection falls back to home`() {
        assertNull(paymentNotificationTarget(emptyList()))
    }

    @Test
    fun `duplicate ids of one collection name that collection`() {
        assertEquals("c1", paymentNotificationTarget(listOf("c1", "c1")))
    }
}
