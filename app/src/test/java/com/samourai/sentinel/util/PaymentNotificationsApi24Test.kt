package com.samourai.sentinel.util

import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * minSdk 24 has no notification channels: nothing can be matched by channel,
 * so clearing on hide has to work from the tag and the recorded ids alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], application = Application::class)
class PaymentNotificationsApi24Test {

    private lateinit var context: Context
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
    }

    private fun post(id: Int) = PaymentNotifications.post(
        context = context,
        id = id,
        formattedAmount = "0.001 BTC",
        streetMode = false,
        hideAsTasks = false,
        contentIntent = { PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE) },
    )

    @Test
    fun `a payment posted on API 24 carries the tag and is cleared by the normal path`() {
        assertTrue(post(2403))
        assertEquals(listOf(PaymentNotifications.TAG), manager.activeNotifications.map { it.tag })
        assertEquals(1, PaymentNotifications.clearPosted(context))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun `without channels the others are left alone and the recorded ids still clear`() {
        post(1)
        NotificationManagerCompat.from(context).notify(
            "tor", 2,
            NotificationCompat.Builder(context, "OTHER").setSmallIcon(android.R.drawable.ic_dialog_info).build(),
        )
        assertEquals(1, PaymentNotifications.clearPosted(context, manager) { emptyArray() })
        assertEquals(listOf(2), manager.activeNotifications.map { it.id })
    }
}
