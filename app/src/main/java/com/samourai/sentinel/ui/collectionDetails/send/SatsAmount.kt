package com.samourai.sentinel.ui.collectionDetails.send

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * #612: the Send amount as whole sats, parsed from and formatted to the
 * BTC text the field shows without going through a Double.
 *
 * The round trip through a Double lost a sat for some values: 0.29 BTC
 * became 28,999,999.999999996 sats and truncated to 28,999,999.
 */
internal object SatsAmount {

    const val SATS_PER_BTC = 100_000_000L

    /** 21 million BTC. Anything above this is not an amount. */
    const val MAX_SATS = 21_000_000L * SATS_PER_BTC

    /**
     * Cap input before regex/BigDecimal work so a huge paste (for example
     * 1M digits) cannot stall the UI thread. 21000000.00000000 is 17 chars.
     */
    const val MAX_INPUT_LENGTH = 32

    private val PLAIN_DECIMAL = Regex("^[0-9]*(\\.[0-9]*)?$")

    private val SPACE_VARIANTS = charArrayOf(' ', '\u00A0', '\u202F', '\u2009')

    /**
     * [text] in BTC as sats. Null when it exceeds [MAX_INPUT_LENGTH], is
     * not a plain non-negative decimal (digits and at most one '.'), has a
     * non-zero digit past the eighth decimal place, or is more than [MAX_SATS].
     */
    fun parseBtc(text: String): Long? {
        if (text.length > MAX_INPUT_LENGTH) return null
        val t = text.trim()
        if (t.isEmpty() || t == "." || !PLAIN_DECIMAL.matches(t)) return null
        val sats = try {
            BigDecimal(t).movePointRight(8).longValueExact()
        } catch (e: ArithmeticException) {
            return null
        } catch (e: NumberFormatException) {
            return null
        }
        if (sats < 0L || sats > MAX_SATS) return null
        return sats
    }

    /**
     * [text] as a plain non-negative decimal fiat amount, or null when
     * unparsable or over [MAX_INPUT_LENGTH].
     */
    fun parseFiat(text: String): BigDecimal? {
        if (text.length > MAX_INPUT_LENGTH) return null
        val t = text.trim()
        if (t.isEmpty() || t == "." || !PLAIN_DECIMAL.matches(t)) return null
        return try {
            BigDecimal(t)
        } catch (e: NumberFormatException) {
            null
        }
    }

    /**
     * #622 review: the fiat field shows the amount in the user's locale
     * (1.234,56 in de-DE, 1 234,56 in fr-FR) but [parseFiat] only reads a
     * plain '.' decimal, so editing the app's own figure, or typing 10,50,
     * parsed as nothing.
     *
     * Turns what the field holds into the plain decimal [parseFiat] reads,
     * using [symbols] (the same locale the field is formatted with):
     *  - the locale's decimal separator becomes '.';
     *  - the other of '.' and ',' is taken as a decimal separator too, unless
     *    it is this locale's grouping separator (a typed '.' in de-DE is a
     *    thousands separator, a typed ',' in en-US likewise);
     *  - the locale's grouping separator, and the space variants (space,
     *    no-break space, narrow no-break space, thin space) some locales and
     *    keyboards use for it, count as grouping.
     *
     * #798 review: a grouping separator is accepted only inside a valid
     * group, so de-DE "10.50" or en-US "10,50" is refused instead of being
     * read as 1050. With grouping present in the integer part:
     *  - every grouping separator comes before the decimal separator;
     *  - the last group, just before the decimal separator or the end, has
     *    3 or 4 digits;
     *  - the leading group has 1 to 3 digits;
     *  - a group between them has 3 digits, or 2 digits when [locale] groups
     *    Indian-style (en-IN 12,34,567);
     *  - a group between them may also have 4 digits when the grouping
     *    separator appears two or more times and the last group has 3
     *    digits, which is one digit inserted mid-number (de-DE
     *    "1.2834.567");
     *  - every grouping separator is the same kind: all the locale's own
     *    separator, or all space variants (regular space, no-break space,
     *    narrow no-break space, thin space), so de-DE "1 234.567" is refused
     *    instead of being read as 1234567. A locale that groups with a space
     *    accepts any space variant.
     * So "1.234" and "1.234.567,89" in de-DE parse, while "10.50", "1.0.5",
     * a leading ".500" and a trailing "1." in de-DE are refused.
     *
     * The last group may be 4 digits, not only 3. The live formatter groups
     * the field after every key, so the next digit typed after it shows
     * "1.234" arrives as "1.2345", which is then regrouped to "12.345". A
     * pasted "1.23456" (last group 5) is refused.
     *
     * [locale] is the locale [symbols] came from. It defaults to the format
     * locale, which is what NumberFormat.getNumberInstance() uses.
     *
     * Null when the text is over [MAX_INPUT_LENGTH], breaks the grouping
     * rule, or is anything but digits and one decimal separator. Text with
     * no digits and no decimal separator (blank, or only grouping) gives "".
     */
    fun normalizeFiat(
        text: String,
        symbols: DecimalFormatSymbols,
        locale: Locale = Locale.getDefault(Locale.Category.FORMAT),
    ): String? {
        if (text.length > MAX_INPUT_LENGTH) return null
        val decimal = symbols.decimalSeparator
        val grouping = symbols.groupingSeparator
        val otherDecimal = if (decimal == '.') ',' else '.'

        fun isSpace(c: Char) = c in SPACE_VARIANTS
        fun isGrouping(c: Char) = c == grouping || (isSpace(c) && c != decimal)

        val integerGroups = ArrayList<StringBuilder>()
        var group = StringBuilder()
        val fraction = StringBuilder()
        var seenDecimal = false
        var sawGrouping = false
        // Which kind of grouping separator was seen: the locale's own, a
        // space variant, or both (refused below).
        var sawLocaleGrouping = false
        var sawSpaceGrouping = false
        for (c in text) {
            when {
                c == decimal -> {
                    if (seenDecimal) return null
                    seenDecimal = true
                    integerGroups.add(group)
                    group = StringBuilder()
                }
                isGrouping(c) -> {
                    // Grouping after the decimal separator is not grouping.
                    if (seenDecimal) return null
                    sawGrouping = true
                    if (c == grouping) sawLocaleGrouping = true else sawSpaceGrouping = true
                    integerGroups.add(group)
                    group = StringBuilder()
                }
                c == otherDecimal -> {
                    if (seenDecimal) return null
                    seenDecimal = true
                    integerGroups.add(group)
                    group = StringBuilder()
                }
                else -> {
                    val digit = Character.digit(c, 10)
                    if (digit < 0) return null
                    (if (seenDecimal) fraction else group).append('0' + digit)
                }
            }
        }
        if (!seenDecimal) integerGroups.add(group)

        val hasDigits = integerGroups.any { it.isNotEmpty() } || fraction.isNotEmpty()
        if (!hasDigits && !seenDecimal) return ""

        if (sawGrouping) {
            // Every grouping separator in one input has to be the same kind.
            // A locale that groups with a space accepts any space variant.
            if (sawLocaleGrouping && sawSpaceGrouping && grouping !in SPACE_VARIANTS) return null
            if (integerGroups.any { it.isEmpty() }) return null
            if (integerGroups.first().length !in 1..3) return null
            // 3 or 4, not exactly 3: the live formatter groups the field
            // after each key, so typing 5 after it shows "1.234" gives
            // "1.2345" before it regroups to "12.345". One key adds at most
            // one digit, so 5 or more is a paste and is refused.
            if (integerGroups.last().length !in 3..4) return null
            val minMiddleGroup = if (usesIndianGrouping(locale)) 2 else 3
            // A grouping separator that appears twice or more cannot be a
            // decimal separator, so when the last group is a normal 3 digits,
            // a middle group of 4 is one digit inserted mid-number (de-DE
            // "1.2834.567") and is read as typed, then regrouped.
            val maxMiddleGroup =
                if (integerGroups.size >= 3 && integerGroups.last().length == 3) 4 else 3
            for (i in 1 until integerGroups.size - 1) {
                if (integerGroups[i].length !in minMiddleGroup..maxMiddleGroup) return null
            }
        }

        val whole = integerGroups.joinToString("") { it.toString() }
        val plain = if (seenDecimal) "$whole.$fraction" else whole
        return if (PLAIN_DECIMAL.matches(plain)) plain else null
    }

    /**
     * Languages whose locales group Indian-style (3, then 2s: 12,34,567) in
     * the CLDR data Android's ICU uses, whatever the script or region.
     */
    private val INDIAN_GROUPING_LANGUAGES = setOf(
        "as", "bn", "brx", "ccp", "dz", "gu", "hi", "kxv", "ml", "mr", "ne", "or", "sa", "te", "xnr",
    )

    /**
     * True when [locale] groups Indian-style, so 2-digit middle groups such
     * as "1,23,456" are valid there.
     *
     * On Android, java.text is ICU, and the locale's own integer format of
     * 1234567890 shows it ("1,23,45,67,890"). The desktop JDK's java.text,
     * which the JVM unit tests run on, only groups in 3s, so a list of the
     * locales CLDR marks as Indian-style is checked as well.
     *
     * The result is cached per locale, so the formatter is built once per
     * locale rather than on every keystroke.
     */
    private fun usesIndianGrouping(locale: Locale): Boolean =
        indianGroupingByLocale.computeIfAbsent(locale) {
            showsIndianGrouping(NumberFormat.getIntegerInstance(it).format(1_234_567_890L)) ||
                isKnownIndianGroupingLocale(it)
        }

    private val indianGroupingByLocale = ConcurrentHashMap<Locale, Boolean>()

    /**
     * True when [shown], a locale's own formatting of a 10-digit integer,
     * shows Indian-style grouping: the last group has 3 digits and an
     * earlier group has 2 ("1,23,45,67,890"). Western grouping
     * ("1,234,567,890") and grouping in 2s throughout ("12 34 56 78 90",
     * Tokelau) are false.
     */
    internal fun showsIndianGrouping(shown: String): Boolean {
        val runs = ArrayList<Int>()
        var run = 0
        var i = 0
        while (i < shown.length) {
            val cp = shown.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.digit(cp, 10) >= 0) {
                run++
            } else if (run > 0) {
                runs.add(run)
                run = 0
            }
        }
        if (run > 0) runs.add(run)
        return runs.size >= 2 && runs.last() == 3 && (0 until runs.size - 1).any { runs[it] == 2 }
    }

    private fun isKnownIndianGroupingLocale(locale: Locale): Boolean {
        val language = locale.language
        if (language in INDIAN_GROUPING_LANGUAGES) return true
        val script = locale.script
        val country = locale.country
        return when (language) {
            "en" -> country == "IN"
            // Punjabi groups Indian-style in Gurmukhi, not in Arabic script
            // (pa-PK, pa-Arab).
            "pa" -> script != "Arab" && !(script.isEmpty() && country == "PK")
            // Tamil groups Indian-style except in Singapore and Malaysia.
            "ta" -> country != "SG" && country != "MY"
            else -> false
        }
    }

    /**
     * The field text for the plain decimal [plain] (as [normalizeFiat]
     * returns it), grouped and separated for the locale of [format]. The
     * fraction is kept as typed, so a trailing separator or a trailing zero
     * (10, or 10,0 on the way to 10,05) is not lost while typing.
     */
    fun formatFiatInput(plain: String, format: NumberFormat): String {
        val dot = plain.indexOf('.')
        val whole = (if (dot < 0) plain else plain.substring(0, dot)).ifEmpty { "0" }
        val grouped = format.format(BigDecimal(whole).setScale(0, RoundingMode.DOWN))
        if (dot < 0) return grouped
        val decimal = (format as? DecimalFormat)?.decimalFormatSymbols?.decimalSeparator
            ?: DecimalFormatSymbols.getInstance().decimalSeparator
        return grouped + decimal + plain.substring(dot + 1)
    }

    /**
     * Converts fiat [text] at whole-currency-per-BTC [ratePerBtc] into whole
     * sats without Float/Double rounding loss. Null when unparsable, when
     * [ratePerBtc] is not positive, or when the BTC value exceeds 21M BTC.
     */
    fun fiatToSats(text: String, ratePerBtc: Long): Long? {
        if (ratePerBtc <= 0L) return null
        val fiat = parseFiat(text) ?: return null
        val maxFiat = BigDecimal.valueOf(21_000_000L).multiply(BigDecimal.valueOf(ratePerBtc))
        if (fiat > maxFiat) return null
        val sats = try {
            fiat.movePointRight(8)
                .divide(BigDecimal.valueOf(ratePerBtc), 0, RoundingMode.DOWN)
                .longValueExact()
        } catch (e: ArithmeticException) {
            return null
        }
        if (sats < 0L || sats > MAX_SATS) return null
        return sats
    }

    /** Exact fiat display amount for [sats] at [ratePerBtc], without Float/Double. */
    fun satsToFiat(sats: Long, ratePerBtc: Long): BigDecimal {
        if (sats <= 0L || ratePerBtc <= 0L) return BigDecimal.ZERO
        return toBtc(sats).multiply(BigDecimal.valueOf(ratePerBtc))
    }

    /** [sats] as BTC text with eight decimal places, always with a '.'. */
    fun formatBtc(sats: Long): String = BigDecimal.valueOf(sats, 8).toPlainString()

    /** [sats] as BTC, for display formatters that take a number. Exact. */
    fun toBtc(sats: Long): BigDecimal = BigDecimal.valueOf(sats, 8)
}
