package com.samourai.sentinel.util

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
import timber.log.Timber
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.samourai.sentinel.R

/**
 * Payment notifications and Hide as Tasks. The system prints the app
 * name, Sentinel, above every notification, so a payment alert gives the
 * app away. While the icon is hidden none is posted, and the ones already
 * showing are cleared when the user hides. Import and Tor notifications
 * are not touched.
 */
object PaymentNotifications {

    const val CHANNEL_ID = "PAYMENTS_CHANNEL"

    /** Marks notifications posted from here, for [clearPosted]. */
    const val TAG = "payment"

    fun shouldPost(hideAsTasks: Boolean): Boolean = !hideAsTasks

    /**
     * A notification is a payment one when it carries [TAG], or when it
     * sits on the payments channel (API 26+). The channel check also
     * catches ones posted by an earlier version, before the tag existed.
     */
    fun isPayment(tag: String?, channelId: String?): Boolean =
        tag == TAG || channelId == CHANNEL_ID

    /**
     * Posts the payment notification, unless Hide as Tasks is on.
     * @return true when it was posted
     */
    fun post(
        context: Context,
        id: Int,
        formattedAmount: String,
        streetMode: Boolean,
        hideAsTasks: Boolean,
        contentIntent: () -> PendingIntent,
    ): Boolean {
        if (!shouldPost(hideAsTasks)) return false
        val contentText = PaymentNotificationPrivacy.privateText(formattedAmount, streetMode)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sentinel)
            .setContentTitle(PaymentNotificationPrivacy.TITLE)
            .setContentText(contentText)
            .setTicker(PaymentNotificationPrivacy.TICKER)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        PaymentNotificationPrivacy.applyLockScreenPrivacy(
            builder,
            context,
            CHANNEL_ID,
            R.drawable.ic_sentinel,
            PaymentNotificationPrivacy.TITLE,
        )
        builder.setContentIntent(contentIntent())
        NotificationManagerCompat.from(context).notify(TAG, id, builder.build())
        record(context, id)
        return true
    }

    private const val IDS_PREFS = "payment_notification_ids"
    private const val IDS_KEY = "ids"

    /** Enough for any run of unread payments; the oldest ids drop first. */
    private const val MAX_RECORDED_IDS = 100

    /**
     * Ids of the payment notifications this version posted. Clearing on hide
     * cancels these by tag and id, so it doesn't depend on the system
     * listing them back (API 24 didn't, on a device, even for ones carrying
     * the tag).
     */
    private fun recordedIds(context: Context): List<Int> {
        val raw = context.getSharedPreferences(IDS_PREFS, Context.MODE_PRIVATE).getString(IDS_KEY, null)
            ?: return emptyList()
        return raw.split(',').mapNotNull { it.toIntOrNull() }
    }

    private fun record(context: Context, id: Int) {
        val ids = (recordedIds(context).filter { it != id } + id).takeLast(MAX_RECORDED_IDS)
        context.getSharedPreferences(IDS_PREFS, Context.MODE_PRIVATE).edit()
            .putString(IDS_KEY, ids.joinToString(","))
            .apply()
    }

    private fun forgetAll(context: Context) {
        context.getSharedPreferences(IDS_PREFS, Context.MODE_PRIVATE).edit().remove(IDS_KEY).apply()
    }

    /**
     * Cancels every payment notification still showing: the ones this
     * version recorded, plus any the system lists as payment ones (tag, or
     * the payments channel on API 26+). The listing is best effort.
     * @return how many were cancelled
     */
    fun clearPosted(context: Context): Int {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return 0
        return clearPosted(context, manager) { manager.activeNotifications }
    }

    /** [listShowing] is a seam for tests: it stands in for the system's listing. */
    internal fun clearPosted(
        context: Context,
        manager: NotificationManager,
        listShowing: () -> Array<StatusBarNotification>,
    ): Int {
        val targets = LinkedHashSet<Pair<String?, Int>>()
        val recorded = recordedIds(context)
        recorded.forEach { targets += TAG to it }
        var listed = 0
        try {
            for (active in listShowing()) {
                listed++
                val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    active.notification.channelId
                } else {
                    null
                }
                if (isPayment(active.tag, channel)) targets += active.tag to active.id
            }
        } catch (e: RuntimeException) {
            Timber.w(e, "Payment notifications: couldn't list the showing ones")
        }
        for ((tag, id) in targets) {
            try {
                manager.cancel(tag, id)
            } catch (e: RuntimeException) {
                Timber.w(e, "Payment notifications: couldn't cancel one")
            }
        }
        forgetAll(context)
        val cancelled: Int = targets.size
        val recordedCount: Int = recorded.size
        Timber.i("Payment notifications: cancelled %d (recorded %d, showing %d)", cancelled, recordedCount, listed)
        return cancelled
    }
}
