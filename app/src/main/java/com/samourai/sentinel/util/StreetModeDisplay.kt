package com.samourai.sentinel.util

/**
 * Street Mode is shoulder-surfing protection. It hides an amount a glance
 * can read as a balance or a payment size. A miner fee is not one of
 * those: the user has to be able to check it before signing or exporting
 * a PSBT. A label is how transactions and coins are told apart, so it
 * stays on screen too.
 *
 * Amount surfaces ask this helper instead of deciding on their own.
 * The masked display preference is a separate choice and still applies
 * to a miner fee. Payment notifications do not ask here.
 */
object StreetModeDisplay {

    enum class Surface {
        /** Balance, payment size, transaction amount, or coin value. */
        BALANCE,

        /** Compose or sweep miner fee, including the review diagram fee. */
        MINER_FEE,

        /** Transaction or coin label. */
        LABEL,

        /**
         * The receive request fields. They are the amount the user is
         * typing, not a wallet balance, so Street Mode leaves them as typed.
         */
        RECEIVE_REQUEST,
    }

    fun masks(streetMode: Boolean, surface: Surface): Boolean = when (surface) {
        Surface.BALANCE -> streetMode
        Surface.MINER_FEE -> false
        Surface.LABEL -> false
        Surface.RECEIVE_REQUEST -> false
    }

    fun showsLabel(streetMode: Boolean): Boolean = !masks(streetMode, Surface.LABEL)

    /**
     * A balance or payment amount. Street Mode replaces it with the
     * shared mask. Otherwise the display preference decides.
     */
    fun formatBalance(
        sats: Long,
        pref: String?,
        streetMode: Boolean,
        diagramStyle: Boolean = false,
    ): String = BalanceDisplayFormatter.formatForDisplay(
        sats,
        pref,
        masks(streetMode, Surface.BALANCE),
        diagramStyle,
    )

    /**
     * A miner fee. Street Mode does not mask it. The display preference
     * still does, including the masked preference.
     */
    fun formatMinerFee(
        sats: Long,
        pref: String?,
        streetMode: Boolean,
        diagramStyle: Boolean = false,
    ): String = BalanceDisplayFormatter.formatForDisplay(
        sats,
        pref,
        masks(streetMode, Surface.MINER_FEE),
        diagramStyle,
    )

    /** An amount that already has its own clear-text rendering. */
    fun amountText(clearText: String, streetMode: Boolean): String =
        if (masks(streetMode, Surface.BALANCE)) BalanceDisplayFormatter.MASKED_TEXT else clearText

    /** The receive request field. Street Mode does not rewrite what was typed. */
    fun receiveRequestText(typed: String, streetMode: Boolean): String =
        if (masks(streetMode, Surface.RECEIVE_REQUEST)) {
            BalanceDisplayFormatter.MASKED_TEXT
        } else {
            typed
        }
}
