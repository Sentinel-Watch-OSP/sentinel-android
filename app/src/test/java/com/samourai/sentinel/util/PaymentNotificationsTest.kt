package com.samourai.sentinel.util

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hide as Tasks: no payment notification is posted while hidden, the ones
 * already showing are cleared when the user hides, and nothing else (import
 * progress, Tor) is touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PaymentNotificationsTest {

    private lateinit var context: Context
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
        manager.createNotificationChannel(
            NotificationChannel(PaymentNotifications.CHANNEL_ID, "Payments", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel("OTHER_CHANNEL", "Other", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun intent(): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)

    private fun post(hidden: Boolean, id: Int = 7) = PaymentNotifications.post(
        context = context,
        id = id,
        formattedAmount = "0.001 BTC",
        streetMode = false,
        hideAsTasks = hidden,
        contentIntent = ::intent,
    )

    private fun postOther(tag: String?, id: Int, channel: String) {
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Other")
            .build()
        NotificationManagerCompat.from(context).notify(tag, id, notification)
    }

    @Test
    fun `a payment is posted when Hide as Tasks is off`() {
        assertTrue(PaymentNotifications.shouldPost(hideAsTasks = false))
        assertTrue(post(hidden = false))
        val active = manager.activeNotifications
        assertEquals(1, active.size)
        assertEquals(PaymentNotifications.TAG, active[0].tag)
        assertEquals(PaymentNotifications.CHANNEL_ID, active[0].notification.channelId)
    }

    @Test
    fun `no payment is posted while Hide as Tasks is on`() {
        assertFalse(PaymentNotifications.shouldPost(hideAsTasks = true))
        assertFalse(post(hidden = true))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun `a payment is recognized by its tag or by the payments channel`() {
        assertTrue(PaymentNotifications.isPayment(PaymentNotifications.TAG, null))
        assertTrue(PaymentNotifications.isPayment(null, PaymentNotifications.CHANNEL_ID))
        assertFalse(PaymentNotifications.isPayment(null, null))
        assertFalse(PaymentNotifications.isPayment("import", "OTHER_CHANNEL"))
    }

    @Test
    fun `clearing removes payment notifications and leaves the others`() {
        post(hidden = false, id = 1)
        post(hidden = false, id = 2)
        // Posted by an earlier version: no tag, but on the payments channel.
        postOther(tag = null, id = 3, channel = PaymentNotifications.CHANNEL_ID)
        // Import and Tor notifications must survive.
        postOther(tag = null, id = 4, channel = "OTHER_CHANNEL")
        postOther(tag = "tor", id = 5, channel = "OTHER_CHANNEL")
        assertEquals(5, manager.activeNotifications.size)

        assertEquals(3, PaymentNotifications.clearPosted(context))

        val left = manager.activeNotifications.map { it.id }.sorted()
        assertEquals(listOf(4, 5), left)
    }

    @Test
    fun `clearing with nothing showing does nothing`() {
        assertEquals(0, PaymentNotifications.clearPosted(context))
    }

    @Test
    fun `clearing cancels the ones this version posted even when the system lists nothing`() {
        post(hidden = false, id = 11)
        post(hidden = false, id = 12)
        postOther(tag = null, id = 13, channel = "OTHER_CHANNEL")
        assertEquals(3, manager.activeNotifications.size)

        val cleared = PaymentNotifications.clearPosted(context, manager) { emptyArray() }

        assertEquals(2, cleared)
        assertEquals(listOf(13), manager.activeNotifications.map { it.id })
    }

    @Test
    fun `clearing still cancels the recorded ones when the listing throws`() {
        post(hidden = false, id = 21)
        postOther(tag = "tor", id = 22, channel = "OTHER_CHANNEL")

        val cleared = PaymentNotifications.clearPosted(context, manager) { throw SecurityException("no listing") }

        assertEquals(1, cleared)
        assertEquals(listOf(22), manager.activeNotifications.map { it.id })
    }

    @Test
    fun `a payment held back while hidden is not recorded`() {
        assertFalse(post(hidden = true, id = 31))
        post(hidden = false, id = 32)
        assertEquals(1, PaymentNotifications.clearPosted(context, manager) { emptyArray() })
    }

    @Test
    fun `clearing forgets the recorded ids`() {
        post(hidden = false, id = 41)
        assertEquals(1, PaymentNotifications.clearPosted(context, manager) { emptyArray() })
        assertEquals(0, PaymentNotifications.clearPosted(context, manager) { emptyArray() })
    }

    @Test
    fun `only the latest hundred ids are kept`() {
        for (id in 1..150) post(hidden = false, id = id)
        assertEquals(100, PaymentNotifications.clearPosted(context, manager) { emptyArray() })
        // The 50 oldest were not recorded, so only the system listing would have found them.
        assertEquals((1..50).toList(), manager.activeNotifications.map { it.id }.sorted())
    }

    @Test
    fun `Erase cancels the payment notifications and empties the recorded ids`() {
        val prefs = com.samourai.sentinel.ui.utils.PrefsUtil(context)
        assertTrue(post(hidden = false, id = 11))
        val ids = context.getSharedPreferences("payment_notification_ids", Context.MODE_PRIVATE)
        assertTrue(ids.contains("ids"))

        assertTrue(com.samourai.sentinel.disguise.DisguiseCoordinator.forApp(context, prefs).restoreForErase())

        assertFalse(ids.contains("ids"))
        assertTrue(manager.activeNotifications.none { it.tag == PaymentNotifications.TAG })
    }
}
