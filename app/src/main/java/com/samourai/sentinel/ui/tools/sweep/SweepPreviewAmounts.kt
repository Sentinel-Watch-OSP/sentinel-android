package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.StreetModeDisplay

/**
 * #643: the two amounts the sweep preview shows, the balance of the
 * unspent outputs and the cost of the sweep transaction. Street mode
 * masks the balance through [StreetModeDisplay], the same mask the
 * send surfaces use. The miner fee stays visible in Street Mode: it
 * does not reveal the wallet balance or the amount being swept, and
 * the user checks it before sweeping. A masked display preference
 * still hides the fee, the same rule the send screen uses. The
 * sat/vB rate is not an amount and stays visible. With street mode
 * off and the preference unmasked, the readouts are unchanged.
 */
internal object SweepPreviewAmounts {

    fun balanceText(sats: Long, streetMode: Boolean): String =
        if (StreetModeDisplay.masks(streetMode, StreetModeDisplay.Surface.BALANCE)) {
            BalanceDisplayFormatter.format(sats, BalanceDisplayMode.MASKED)
        } else {
            "${MonetaryUtil.getInstance().getBTCDecimalFormat(sats)} BTC"
        }

    fun costText(
        feeSats: Long,
        streetMode: Boolean,
        balanceDisplayMode: String?,
    ): String {
        // Street Mode does not mask a miner fee. The masked display
        // preference does, via the same formatter the send fee uses.
        // When the fee is shown, the sweep preview keeps its sat count.
        val rendered = StreetModeDisplay.formatMinerFee(feeSats, balanceDisplayMode, streetMode)
        if (rendered == BalanceDisplayFormatter.MASKED_TEXT) {
            return rendered
        }
        return "$feeSats sats"
    }
}
