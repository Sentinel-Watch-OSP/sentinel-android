package com.samourai.sentinel.ui.utils

import android.content.Context
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import androidx.core.content.ContextCompat
import kotlin.math.pow

/**
 * #635: zebra striping for raw bitcoin addresses - Sparrow's
 * AddressLabelSkin shape, per the spec locked in #635's comment
 * thread (light #6E6E6E on white, dark #9E9E9E on #121212 - both
 * met here by the blend rule instead of hard-coded pairs).
 *
 * The string splits into 4-char chunks; every other chunk of the
 * run dims toward the background so the eye can walk the address
 * chunk by chunk against a second rendering of the same string - a
 * verification aid, never decoration.
 *
 * Colour rule, from the locked spec: normal chunks keep the
 * theme's own text colour (the theme already owes 4.5:1);
 * alternate chunks blend that colour toward the theme background
 * by ~37% of the run, then clamp to 3:1 against the background -
 * the WCAG large-text floor - so no theme can render the stripe
 * unreadable. A background that cannot clear 3:1 at any blend
 * falls back to the full text colour: readable beats striped.
 *
 * The spans only recolor: the plain string survives intact, so
 * TalkBack speaks the full true address and copy/share still
 * carry it verbatim. No contentDescription rewrite is needed on
 * the caller unless it wants the reveal said aloud (#635 stage 2).
 */
object ZebraStripedAddress {

    /** Sparrow's chunk length - bc1q, then 4/4/4. */
    const val CHUNK = 4

    private const val BLEND_TOWARD_BACKGROUND = 0.37f
    private const val MIN_CONTRAST = 3.0
    private const val CONTRAST_STEP = 0.05f

    /**
     * The painted To-field contents and the cursor to restore.
     * [cursor] is -1 when the caller had no selection, and is
     * otherwise clamped to the string.
     */
    data class FieldPaint(val text: CharSequence, val cursor: Int)

    /**
     * The address with its every-other-4-char chunk tinted. Never
     * shorter than the plain string; an empty or single-chunk
     * address returns unspanned.
     */
    fun stripe(context: Context, address: String): CharSequence =
        stripe(address, themeTextColor(context), themeBackgroundColor(context))

    /**
     * Same as [stripe] with colours supplied by the caller, so the
     * chunking and the 3:1 clamp can be tested without a theme.
     */
    fun stripe(address: String, textColor: Int, backgroundColor: Int): CharSequence {
        if (address.isEmpty()) return address
        val text = SpannableStringBuilder(address)
        if (address.length <= CHUNK) return text
        val alternate = alternateColor(textColor, backgroundColor)
        var odd = true
        var start = CHUNK
        while (start < address.length) {
            if (odd) {
                val end = minOf(start + CHUNK, address.length)
                text.setSpan(
                    ForegroundColorSpan(alternate),
                    start,
                    end,
                    Spanned.SPAN_INCLUSIVE_EXCLUSIVE,
                )
                start = end
            } else {
                start += CHUNK
            }
            odd = !odd
        }
        return text
    }

    /**
     * #729: [address] split into display lines that break only between
     * [CHUNK]-character chunks, never inside one, so the stripe stays
     * readable chunk by chunk across a wrap. Greedy: each line takes
     * as many whole chunks as [fits] accepts; a single chunk that does
     * not fit still gets a line of its own (never split, never
     * dropped). Joining the lines gives back [address] exactly.
     */
    fun chunkLines(address: String, fits: (String) -> Boolean): List<String> {
        if (address.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        val line = StringBuilder()
        for (chunk in address.chunked(CHUNK)) {
            if (line.isNotEmpty() && !fits(line.toString() + chunk)) {
                lines += line.toString()
                line.setLength(0)
            }
            line.append(chunk)
        }
        lines += line.toString()
        return lines
    }

    /**
     * #729: [stripe] laid out on [chunkLines] - the striped address
     * with a line break between the chunk-aligned lines. The breaks
     * only ever sit between chunks, the stripe spans keep their
     * characters, and removing the breaks gives back [address]. The
     * caller speaks the plain [address], never this text.
     */
    fun stripeChunkWrapped(
        address: String,
        textColor: Int,
        backgroundColor: Int,
        fits: (String) -> Boolean,
    ): CharSequence {
        val striped = stripe(address, textColor, backgroundColor)
        val lines = chunkLines(address, fits)
        if (lines.size <= 1) return striped
        val text = SpannableStringBuilder(striped)
        var boundary = address.length
        for (index in lines.lastIndex downTo 1) {
            boundary -= lines[index].length
            text.insert(boundary, LINE_BREAK)
        }
        return text
    }

    fun stripeChunkWrapped(
        context: Context,
        address: String,
        fits: (String) -> Boolean,
    ): CharSequence = stripeChunkWrapped(
        address,
        themeTextColor(context),
        themeBackgroundColor(context),
        fits,
    )

    private const val LINE_BREAK = "\n"

    /**
     * Paint an editable address field. A valid address stripes; a
     * partial, invalid or empty value comes back as the plain string
     * with any leftover stripe spans dropped. The character content
     * is never rewritten. The cursor keeps its offset, clamped to
     * the string (or left at -1 if the caller had no selection).
     */
    fun paintField(
        current: String,
        valid: Boolean,
        cursor: Int,
        textColor: Int = 0,
        backgroundColor: Int = 0,
    ): FieldPaint {
        val painted = if (valid) {
            stripe(current, textColor, backgroundColor)
        } else {
            current
        }
        val nextCursor = if (cursor < 0) cursor else cursor.coerceIn(0, current.length)
        return FieldPaint(painted, nextCursor)
    }

    fun paintField(
        context: Context,
        current: String,
        valid: Boolean,
        cursor: Int,
    ): FieldPaint = paintField(
        current,
        valid,
        cursor,
        themeTextColor(context),
        themeBackgroundColor(context),
    )

    /** True when [text] already carries zebra [ForegroundColorSpan]s. */
    fun hasStripeSpans(text: CharSequence?): Boolean {
        val spanned = text as? Spanned ?: return false
        return spanned.getSpans(0, spanned.length, ForegroundColorSpan::class.java)
            .isNotEmpty()
    }

    /**
     * Whether the To field needs a setText. A valid address is always
     * re-striped. An invalid or partial value is rewritten only when
     * leftover stripe spans would otherwise stay on the prefix -
     * mid-typing with a still-plain field is left alone, so the IME
     * is not disturbed.
     */
    fun needsRepaint(current: CharSequence?, valid: Boolean): Boolean {
        if (valid) return !current.isNullOrEmpty()
        return hasStripeSpans(current)
    }

    /**
     * WCAG contrast of two packed colours. Internal so the clamp
     * tests can pin the 3:1 floor without re-implementing the math.
     */
    internal fun contrastRatio(a: Int, b: Int): Double {
        val lighter = maxOf(luminance(a), luminance(b))
        val darker = minOf(luminance(a), luminance(b))
        return (lighter + 0.05) / (darker + 0.05)
    }

    /**
     * The alternate chunk colour: the text colour blended toward
     * the background, stepped back toward the text colour until
     * the pair clears 3:1.
     */
    private fun alternateColor(text: Int, background: Int): Int {
        var fraction = BLEND_TOWARD_BACKGROUND
        var color = blend(text, background, fraction)
        while (contrastRatio(color, background) < MIN_CONTRAST && fraction > 0f) {
            fraction = (fraction - CONTRAST_STEP).coerceAtLeast(0f)
            color = blend(text, background, fraction)
        }
        return color
    }

    private fun blend(text: Int, background: Int, fraction: Float): Int =
        Color.argb(
            255,
            lerpChannel(Color.red(text), Color.red(background), fraction),
            lerpChannel(Color.green(text), Color.green(background), fraction),
            lerpChannel(Color.blue(text), Color.blue(background), fraction),
        )

    private fun lerpChannel(from: Int, to: Int, fraction: Float): Int =
        (from + fraction * (to - from)).toInt().coerceIn(0, 255)

    private fun luminance(color: Int): Double {
        fun channel(value: Int): Double {
            val s = value / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    /**
     * One theme colour, dereferenced. An attribute can resolve to a
     * resource reference rather than a raw colour, and
     * resolveAttribute then leaves typed.data holding the resource
     * *id* - a resource id read as ARGB paints a translucent dark
     * navy. #713 device QA leg 6 caught exactly that: this theme
     * never overrides textColorPrimary, so the old call tinted the
     * alternate chunks with a resource id and the stripe read
     * navy-on-dark, far below the 3:1 clamp it owed. References
     * dereference here instead: a ColorStateList yields its
     * default colour.
     */
    private fun themeColor(context: Context, attr: Int): Int? {
        val typed = TypedValue()
        if (!context.theme.resolveAttribute(attr, typed, true)) return null
        if (typed.resourceId != 0) {
            return try {
                ContextCompat.getColorStateList(context, typed.resourceId)
                    ?.defaultColor
            } catch (ignored: Exception) {
                null
            }
        }
        return typed.data
    }

    /**
     * The theme's own text colour - the colour the surrounding text
     * actually paints. android:textColor first (AppThemeV3 sets it
     * to v3_textColor), the dereferenced textColorPrimary as the
     * fallback, white as the last resort.
     */
    private fun themeTextColor(context: Context): Int =
        themeColor(context, android.R.attr.textColor)
            ?: themeColor(context, android.R.attr.textColorPrimary)
            ?: Color.WHITE

    private fun themeBackgroundColor(context: Context): Int =
        themeColor(context, android.R.attr.colorBackground) ?: Color.BLACK
}
