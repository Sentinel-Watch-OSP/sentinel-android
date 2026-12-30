package com.samourai.sentinel.util

/**
 * Global preference controlling how balances are rendered. Tapping a
 * balance display cycles through the modes; the choice is persisted via
 * PrefsUtil and therefore included in Sentinel's settings backup.
 *
 * Street mode (Settings) always overrides this to [MASKED].
 */
enum class BalanceDisplayMode {
    BTC,
    SATS,
    MASKED;

    fun next(): BalanceDisplayMode = when (this) {
        BTC -> SATS
        SATS -> MASKED
        MASKED -> BTC
    }

    companion object {
        fun fromString(value: String?): BalanceDisplayMode =
            values().firstOrNull { it.name == value } ?: BTC
    }
}

object BalanceDisplayFormatter {

    /**
     * #687 made names sacred in masked rows - only the mask may
     * shorten. Three asterisks, so a masked amount never crowds
     * the name column beside it; every surface reads this constant,
     * the literal exists nowhere else.
     */
    const val MASKED_TEXT = "***"

    /**
     * Whether the fiat line under a balance is shown. Fiat follows BTC and
     * sats alike; it is hidden only by street mode, the hide-fiat setting,
     * or the masked display mode.
     */
    fun showsFiat(mode: BalanceDisplayMode, streetMode: Boolean, fiatDisabled: Boolean): Boolean =
        !streetMode && !fiatDisabled && mode != BalanceDisplayMode.MASKED

    /**
     * #643: street mode is the global override for a balance, so the send
     * surfaces read their amounts through this one door instead of each
     * caller re-deriving the mode. Masked whenever [streetMode] is true,
     * whatever the display preference says; otherwise the preference
     * decides, and a missing or unknown value falls back to BTC.
     *
     * A miner fee does not pass street mode here. Compose and sweep ask
     * [StreetModeDisplay], which leaves the fee visible.
     *
     * #698: [diagramStyle] renders the diagram rows' compact amount - no
     * unit suffix, no trailing zero padding - so the review rows carry
     * every significant digit without crowding the name beside them.
     */
    fun formatForDisplay(
        sats: Long,
        pref: String?,
        streetMode: Boolean,
        diagramStyle: Boolean = false,
    ): String =
        if (streetMode) {
            format(sats, BalanceDisplayMode.MASKED, diagramStyle)
        } else {
            format(sats, BalanceDisplayMode.fromString(pref), diagramStyle)
        }

    /**
     * Renders a satoshi amount according to [mode]. Callers enforcing street
     * mode should pass [BalanceDisplayMode.MASKED]. #698: [diagramStyle]
     * drops the unit suffix and the trailing zero padding.
     */
    fun format(
        sats: Long,
        mode: BalanceDisplayMode,
        diagramStyle: Boolean = false,
    ): String = when (mode) {
        BalanceDisplayMode.MASKED -> MASKED_TEXT
        BalanceDisplayMode.SATS -> if (diagramStyle) {
            String.format(java.util.Locale.US, "%,d", sats)
        } else {
            String.format(java.util.Locale.US, "%,d sats", sats)
        }
        BalanceDisplayMode.BTC -> if (diagramStyle) formatBtcCompact(sats) else formatBtc(sats)
    }

    /**
     * #698: the diagram rows' BTC amount - Sparrow's own shape: no unit
     * suffix, no trailing zero padding, every significant digit kept.
     */
    fun formatBtcCompact(sats: Long): String {
        val s = formatBtc(sats).removeSuffix(" BTC")
        val dot = s.lastIndexOf('.')
        return if (dot < 0) s else s.trimEnd('0').trimEnd('.')
    }

    /** Same 8-decimal rendering the app already used for BTC amounts. */
    fun formatBtc(sats: Long): String {
        val df = java.text.DecimalFormat("#")
        df.minimumIntegerDigits = 1
        df.minimumFractionDigits = 8
        df.maximumFractionDigits = 8
        return "${df.format(sats / 1e8)} BTC"
    }
}
