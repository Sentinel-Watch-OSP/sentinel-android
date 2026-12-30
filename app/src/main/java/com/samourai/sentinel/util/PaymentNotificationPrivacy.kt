package com.samourai.sentinel.util

import android.content.Context
import androidx.core.app.NotificationCompat

/**
 * #696: payment notification copy and lock-screen redaction.
 * The unlocked (private) line may show the amount unless street mode
 * is on, in which case it uses the same mask as other surfaces. The
 * public (lock-screen) line never includes an amount.
 */
object PaymentNotificationPrivacy {

    const val TITLE = "Payment received"
    const val TICKER = "Payment received"

    /**
     * Unlocked notification body. [formattedBtcAmount] is the existing
     * BTC readout (value plus unit) used when street mode is off.
     */
    fun privateText(formattedBtcAmount: String, streetMode: Boolean): String {
        val amount = if (streetMode) {
            BalanceDisplayFormatter.MASKED_TEXT
        } else {
            formattedBtcAmount
        }
        return "Amount $amount"
    }

    /** Lock-screen body for payment notifications: title only, never an amount. */
    fun publicText(): String = TITLE

    /**
     * Marks [builder] private and attaches a public version that shows
     * [title] with no amount-bearing text, ticker, or marquee.
     */
    fun applyLockScreenPrivacy(
        builder: NotificationCompat.Builder,
        context: Context,
        channelId: String,
        smallIcon: Int,
        title: String,
    ): NotificationCompat.Builder {
        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(title)
            .setTicker(title)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return builder
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
    }
}
