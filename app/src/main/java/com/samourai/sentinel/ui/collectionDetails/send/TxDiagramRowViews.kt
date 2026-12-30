package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.utils.ZebraStripedAddress

/**
 * #729: binding for one diagram row and the full-width address panel
 * under the diagram. The screen builds a [TxDiagramRowSpec] per row
 * from the pure builder's data and the string resources; this file
 * paints it, so the row and panel behaviour is testable on an inflated
 * layout without standing up the whole send screen.
 */

/** #729: the drawable for [glyph], or null for a row that wears none. */
@DrawableRes
internal fun glyphDrawable(glyph: TxDiagramGlyph): Int? = when (glyph) {
    TxDiagramGlyph.NONE -> null
    TxDiagramGlyph.PAYMENT -> R.drawable.ic_tx_payment_24dp
    TxDiagramGlyph.SELF_TRANSFER -> R.drawable.ic_tx_self_transfer_24dp
    TxDiagramGlyph.CHANGE -> R.drawable.ic_tx_change_24dp
    TxDiagramGlyph.FEE -> R.drawable.ic_tx_fee_24dp
}

/**
 * #729: what one row paints. [tint] recolors the name and value (the
 * zebra grey for alternate rows, amber for a high fee), or null to
 * keep the theme color. [chips] are the collection names, one chip
 * each, in order. [address] is the raw address the panel reveals, null
 * for a row with none (inputs, the aggregate, the fee); [caption] is
 * the panel's caption for it. [spoken] is the row's TalkBack
 * description while closed.
 */
internal class TxDiagramRowSpec(
    val name: String,
    val value: String,
    val tint: Int?,
    val glyph: TxDiagramGlyph,
    val chips: List<String> = emptyList(),
    val address: String? = null,
    val caption: String? = null,
    val spoken: String = "$name $value",
)

/** #729: the footer sentence for one Whirlpool [advisory]. */
internal fun whirlpoolAdvisoryText(ctx: Context, advisory: WhirlpoolAdvisory): String {
    val account = ctx.getString(
        when (advisory.account) {
            WhirlpoolAccount.PREMIX -> R.string.send_tx_diagram_whirlpool_premix
            WhirlpoolAccount.POSTMIX -> R.string.send_tx_diagram_whirlpool_postmix
            WhirlpoolAccount.BAD_BANK -> R.string.send_tx_diagram_whirlpool_badbank
        }
    )
    return if (advisory.collections.isEmpty()) {
        ctx.getString(R.string.send_tx_diagram_whirlpool_advisory_unnamed, account)
    } else {
        ctx.getString(
            R.string.send_tx_diagram_whirlpool_advisory,
            account,
            advisory.collections.joinToString(", "),
        )
    }
}

/** #729: paint [spec] onto an inflated item_tx_diagram_row. */
internal fun bindTxDiagramRow(view: View, spec: TxDiagramRowSpec) {
    val ctx = view.context
    val name = view.findViewById<TextView>(R.id.txDiagramRowName)
    val value = view.findViewById<TextView>(R.id.txDiagramRowValue)
    name.text = spec.name
    value.text = spec.value
    if (spec.tint != null) {
        name.setTextColor(spec.tint)
        value.setTextColor(spec.tint)
    }
    val icon = view.findViewById<ImageView>(R.id.txDiagramRowIcon)
    val drawable = glyphDrawable(spec.glyph)
    if (drawable != null) {
        icon.visibility = View.VISIBLE
        icon.setImageDrawable(ContextCompat.getDrawable(ctx, drawable))
    } else {
        // QA #666 item 3: the slot stays reserved, so every row shares one geometry.
        icon.visibility = View.INVISIBLE
        icon.setImageDrawable(null)
    }
    val chips = view.findViewById<TxDiagramChipFlow>(R.id.txDiagramRowChips)
    chips.removeAllViews()
    spec.chips.forEach { chips.addView(collectionChip(ctx, it)) }
    chips.visibility = if (spec.chips.isEmpty()) View.GONE else View.VISIBLE
    view.contentDescription = spec.spoken
}

/**
 * #729: one quiet collection chip: 9sp secondary text on a faint pill,
 * single line, ellipsized inside its own pill. Not clickable, not
 * focusable, and hidden from accessibility (the row names it).
 */
internal fun collectionChip(ctx: Context, name: String): TextView =
    TextView(ctx).apply {
        text = name
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        setTextColor(ContextCompat.getColor(ctx, R.color.v3_textColorSecondary))
        background = ContextCompat.getDrawable(ctx, R.drawable.bg_tx_diagram_chip)
        val h = dp(ctx, 4f)
        val v = dp(ctx, 1f)
        setPaddingRelative(h, v, h, v)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = false
        isFocusable = false
        isLongClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

private fun dp(ctx: Context, value: Float): Int =
    (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

/**
 * #729: the one-panel-open rule, as pure state. At most one row is
 * open; tapping a closed row opens it (swapping out any other), and
 * tapping the open row closes it.
 */
internal class TxDiagramRevealState {

    sealed interface Transition {
        val opened: Int?
        val closed: Int?

        data class Opened(val index: Int) : Transition {
            override val opened: Int? get() = index
            override val closed: Int? get() = null
        }

        data class Swapped(val from: Int, val to: Int) : Transition {
            override val opened: Int? get() = to
            override val closed: Int? get() = from
        }

        data class Closed(val index: Int) : Transition {
            override val opened: Int? get() = null
            override val closed: Int? get() = index
        }
    }

    /** The open row, or null when the panel is closed. */
    var open: Int? = null
        private set

    fun tap(index: Int): Transition {
        val current = open
        return when (current) {
            null -> Transition.Opened(index).also { open = index }
            index -> Transition.Closed(index).also { open = null }
            else -> Transition.Swapped(current, index).also { open = index }
        }
    }

    /** Close without a transition (a new diagram, or the card going away). */
    fun reset() {
        open = null
    }
}

/**
 * #729: the full-width address panel under the diagram, and the rows
 * that open it.
 *
 * Each row with an address registers here; its tap runs through
 * [TxDiagramRevealState]. The open row is selected (the wash and the
 * accent bar of bg_tx_diagram_row) and the panel shows its caption,
 * its marker and its zebra-striped address, broken only between
 * 4-character chunks at the panel's real width.
 *
 * TalkBack: the row stays the single focusable unit and the panel is
 * hidden from accessibility. Opening announces the caption then the
 * plain address (the stripe spans and line breaks are never spoken),
 * closing announces it hidden, and while open the row's description
 * carries the plain address too, so it can be heard again.
 *
 * Street Mode: amounts are masked by the row text; an explicit tap
 * still reveals the address, the same intent the user unmasks
 * balances with (#635).
 */
internal class TxDiagramAddressPanel(
    private val panel: View,
    private val icon: ImageView,
    private val caption: TextView,
    private val addressView: TextView,
    private val hiddenText: (caption: String) -> String,
    private val announce: (View, CharSequence) -> Unit = { view, text ->
        view.announceForAccessibility(text)
    },
) {
    private class Entry(
        val row: View,
        val address: String,
        val caption: String,
        @DrawableRes val icon: Int?,
        val spoken: String,
    )

    private val state = TxDiagramRevealState()
    private val entries = HashMap<Int, Entry>()
    private var shownAddress: String? = null
    private var laidOutWidth = -1

    init {
        addressView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            // Posted: a text change inside the layout pass would
            // request a layout while one is running.
            if (right - left != oldRight - oldLeft) addressView.post { rewrap() }
        }
    }

    /** The open row's index, or null. */
    val openIndex: Int? get() = state.open

    /** Forget every row and close the panel: a new diagram is being painted. */
    fun reset() {
        entries.values.forEach { it.row.isSelected = false }
        entries.clear()
        state.reset()
        hidePanel()
    }

    /**
     * Make [row] (already bound) tappable to reveal [address] under
     * [caption], with [glyph]'s marker in the caption. [index] is the
     * row's stable position in the diagram.
     */
    fun register(index: Int, row: View, address: String, caption: String, glyph: TxDiagramGlyph) {
        val spoken = row.contentDescription?.toString().orEmpty()
        entries[index] = Entry(row, address, caption, glyphDrawable(glyph), spoken)
        row.isSelected = false
        row.isClickable = true
        row.isFocusable = true
        // A ripple over the selection background, so the row reads as tappable.
        val ripple = TypedValue()
        row.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        if (ripple.resourceId != 0) {
            row.foreground = ContextCompat.getDrawable(row.context, ripple.resourceId)
        }
        row.setOnClickListener { tap(index) }
    }

    /** A tap on the row at [index]. */
    fun tap(index: Int) {
        val entry = entries[index] ?: return
        val transition = state.tap(index)
        transition.closed?.let { closedIndex ->
            entries[closedIndex]?.let { closed ->
                closed.row.isSelected = false
                closed.row.contentDescription = closed.spoken
            }
        }
        val opened = transition.opened
        if (opened == null) {
            hidePanel()
            announce(entry.row, hiddenText(entry.caption))
            return
        }
        val open = entries[opened] ?: return
        open.row.isSelected = true
        open.row.contentDescription = "${open.spoken}, ${open.caption}: ${open.address}"
        showPanel(open)
        announce(open.row, "${open.caption}, ${open.address}")
    }

    private fun showPanel(entry: Entry) {
        caption.text = entry.caption
        if (entry.icon != null) {
            icon.setImageDrawable(ContextCompat.getDrawable(icon.context, entry.icon))
            icon.visibility = View.VISIBLE
        } else {
            icon.setImageDrawable(null)
            icon.visibility = View.GONE
        }
        shownAddress = entry.address
        laidOutWidth = -1
        panel.visibility = View.VISIBLE
        rewrap()
    }

    private fun hidePanel() {
        shownAddress = null
        laidOutWidth = -1
        panel.visibility = View.GONE
        caption.text = ""
        addressView.text = ""
        icon.setImageDrawable(null)
    }

    /**
     * The width the address text gets: the address view's own, or,
     * while the panel has not been laid out yet (it was GONE), the
     * width the card gives it - the panel spans the card's content
     * width, so the first paint already breaks on whole chunks.
     * 0 when neither is known yet.
     */
    private fun addressTextWidth(): Int {
        val pads = addressView.paddingLeft + addressView.paddingRight
        if (addressView.width > 0) return (addressView.width - pads).coerceAtLeast(0)
        val host = panel.parent as? View ?: return 0
        if (host.width <= 0) return 0
        return (
            host.width - host.paddingLeft - host.paddingRight -
                panel.paddingLeft - panel.paddingRight - pads
            ).coerceAtLeast(0)
    }

    /**
     * Lay the open address out on whole chunks at the address view's
     * current text width. Before the first layout the width is unknown,
     * so the address goes in on one logical line and the layout change
     * listener re-wraps it once the real width lands. A width that did
     * not change is not re-wrapped, so this never loops.
     */
    private fun rewrap() {
        val address = shownAddress ?: return
        val width = addressTextWidth()
        if (width == laidOutWidth && addressView.text.isNotEmpty()) return
        laidOutWidth = width
        val paint = addressView.paint
        addressView.text = if (width <= 0) {
            ZebraStripedAddress.stripe(addressView.context, address)
        } else {
            ZebraStripedAddress.stripeChunkWrapped(addressView.context, address) { line ->
                paint.measureText(line) <= width
            }
        }
    }
}
