package com.samourai.sentinel.ui.whatsnew

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.samourai.sentinel.R
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Reserves room for the actions before measuring the entries. Normally only
 * the entries shrink and scroll. On a very short screen, or with a very large
 * font, the other text joins the scroll area so the actions stay reachable.
 */
class WhatsNewDialogLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var initialized = false
    private lateinit var logo: View
    private lateinit var title: View
    private lateinit var scroll: View
    private lateinit var content: LinearLayout
    private lateinit var entries: View
    private lateinit var hint: TextView
    private lateinit var address: TextView
    private lateinit var actions: LinearLayout
    private lateinit var copy: TextView
    private lateinit var dismiss: TextView

    private var mode = -1
    private var initialTop = 0
    private var initialBottom = 0
    private var actionsTop = 0
    private lateinit var margins: Map<View, Int>

    override fun onFinishInflate() {
        super.onFinishInflate()
        logo = findViewById(R.id.whats_new_logo)
        title = findViewById(R.id.whats_new_title)
        scroll = findViewById(R.id.whats_new_entries_scroll)
        content = findViewById(R.id.whats_new_scroll_content)
        entries = findViewById(R.id.whats_new_entry_list)
        hint = findViewById(R.id.whats_new_notes_hint)
        address = findViewById(R.id.whats_new_notes_address)
        actions = findViewById(R.id.whats_new_actions)
        copy = findViewById(R.id.whats_new_copy)
        dismiss = findViewById(R.id.whats_new_dismiss)
        initialTop = paddingTop
        initialBottom = paddingBottom
        actionsTop = actions.paddingTop
        margins = listOf(logo, hint, address).associateWith { params(it).topMargin }
        initialized = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!initialized) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val width = if (widthMode == MeasureSpec.UNSPECIFIED) {
            resources.displayMetrics.widthPixels
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val innerWidth = max(0, width - paddingLeft - paddingRight)
        val screenHeight = resources.displayMetrics.heightPixels
        val available = when (heightMode) {
            MeasureSpec.UNSPECIFIED -> if (screenHeight > 0) screenHeight else Int.MAX_VALUE / 4
            else -> MeasureSpec.getSize(heightMeasureSpec)
        }

        // Measure independent text once, then choose an arrangement before
        // moving any view. Repeated passes must not rearrange a settled dialog.
        val titleFull = heightOfText(title, innerWidth)
        val hintFull = heightOfText(hint, innerWidth)
        val addressFull = heightOfText(address, innerWidth)
        entries.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val entriesHeight = entries.measuredHeight

        setActionPadding(actionsTop)
        measureActions(innerWidth, available)
        val regularActions = actions.measuredHeight
        val regularFixed = initialTop + initialBottom + dp(72) + dp(12) +
            titleFull + dp(12) + hintFull + margins.getValue(hint) +
            addressFull + margins.getValue(address) + regularActions

        var chosen = NORMAL
        if (regularFixed + entriesHeight > available &&
            available - regularFixed < min(entriesHeight, dp(96))
        ) {
            setActionPadding(dp(2))
            measureActions(innerWidth, available)
            val compactActions = actions.measuredHeight
            val compactFixed = dp(8) + dp(4) + compactActions
            val header = dp(36) + dp(4) + titleFull + dp(4)
            val details = hintFull + dp(8) + addressFull + dp(4)
            val minimum = min(entriesHeight, max(dp(32), min(dp(64), hint.lineHeight * 2)))

            chosen = ALL_IN_SCROLL
            if (compactFixed + header + details + minimum <= available) {
                chosen = COMPACT
            } else if (compactFixed + header + minimum <= available) {
                chosen = DETAILS_IN_SCROLL
            }
        }
        arrange(chosen)
        measureActions(innerWidth, available)
        val fixed = measureFixed(innerWidth)
        scroll.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val naturalScroll = scroll.measuredHeight

        val cap = if (screenHeight > 0) (screenHeight * 0.42f).toInt() else available
        val remaining = max(0, available - fixed)
        // When the header or details share the scroll area, use all remaining room.
        val scrollLimit = if (mode >= DETAILS_IN_SCROLL) remaining else min(remaining, cap)
        scroll.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(min(naturalScroll, scrollLimit), MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(fixed + scroll.measuredHeight, heightMeasureSpec),
        )
    }

    private fun heightOfText(view: View, innerWidth: Int): Int {
        view.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return view.measuredHeight - view.paddingTop - view.paddingBottom
    }

    private fun setActionPadding(top: Int) {
        if (actions.paddingTop != top) {
            actions.setPadding(actions.paddingLeft, top, actions.paddingRight, actions.paddingBottom)
        }
    }

    private fun arrange(next: Int) {
        if (mode == next) return
        mode = next
        val top = if (next >= COMPACT) dp(8) else initialTop
        val bottom = if (next >= COMPACT) dp(4) else initialBottom
        setPaddingRelative(paddingStart, top, paddingEnd, bottom)
        actions.setPadding(actions.paddingLeft, if (next >= COMPACT) dp(2) else actionsTop,
            actions.paddingRight, actions.paddingBottom)

        val logoParams = params(logo)
        logoParams.width = if (next >= COMPACT) dp(36) else dp(72)
        logoParams.height = logoParams.width
        logoParams.bottomMargin = if (next >= COMPACT) dp(4) else dp(12)
        params(hint).topMargin = if (next >= COMPACT) dp(8) else margins.getValue(hint)
        params(address).topMargin = if (next >= COMPACT) dp(4) else margins.getValue(address)
        title.setPadding(title.paddingLeft, title.paddingTop, title.paddingRight,
            if (next >= COMPACT) dp(4) else dp(12))

        val rootChildren = ArrayList<View>()
        val scrollChildren = ArrayList<View>()
        if (next >= ALL_IN_SCROLL) {
            scrollChildren += listOf(logo, title)
        } else {
            rootChildren += listOf(logo, title)
        }
        rootChildren += scroll
        scrollChildren += entries
        if (next >= DETAILS_IN_SCROLL) {
            scrollChildren += listOf(hint, address)
        } else {
            rootChildren += listOf(hint, address)
        }
        rootChildren += actions
        val currentRoot = (0 until childCount).map { getChildAt(it) }
        val currentContent = (0 until content.childCount).map { content.getChildAt(it) }
        if (currentRoot != rootChildren || currentContent != scrollChildren) {
            content.removeAllViews()
            removeAllViews()
            for (child in scrollChildren) content.addView(child)
            for (child in rootChildren) addView(child)
        }
    }

    private fun measureActions(innerWidth: Int, available: Int) {
        val copyWidth = naturalWidth(copy)
        val dismissWidth = naturalWidth(dismiss)

        setActions(horizontal = true, weighted = false, copyWidth = copyWidth, dismissWidth = dismissWidth)
        actions.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        if (copyWidth + dismissWidth <= innerWidth) return

        setActions(horizontal = false, weighted = false, copyWidth = copyWidth, dismissWidth = dismissWidth)
        actions.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        if (actions.measuredHeight <= available / 2) return

        // Two stacked actions would take most of a short screen. Share the row instead.
        val stackedHeight = actions.measuredHeight
        setActions(horizontal = true, weighted = true, copyWidth = copyWidth, dismissWidth = dismissWidth)
        actions.measure(
            MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        if (actions.measuredHeight >= stackedHeight) {
            setActions(horizontal = false, weighted = false, copyWidth = copyWidth, dismissWidth = dismissWidth)
            actions.measure(
                MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
        }
    }

    private fun naturalWidth(button: TextView): Int {
        button.measure(
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val shown = button.transformationMethod?.getTransformation(button.text, button) ?: button.text
        val text = ceil(button.paint.measureText(shown.toString())).toInt() +
            button.compoundPaddingLeft + button.compoundPaddingRight
        return max(button.measuredWidth, text)
    }

    private fun setActions(horizontal: Boolean, weighted: Boolean, copyWidth: Int, dismissWidth: Int) {
        actions.orientation = if (horizontal) HORIZONTAL else VERTICAL
        actions.gravity = Gravity.END
        for ((button, natural) in listOf(copy to copyWidth, dismiss to dismissWidth)) {
            val lp = params(button)
            when {
                weighted -> {
                    lp.width = 0
                    lp.weight = max(1, natural).toFloat()
                }
                horizontal -> {
                    lp.width = LayoutParams.WRAP_CONTENT
                    lp.weight = 0f
                }
                else -> {
                    lp.width = LayoutParams.MATCH_PARENT
                    lp.weight = 0f
                }
            }
        }
    }

    private fun measureFixed(innerWidth: Int): Int {
        var total = paddingTop + paddingBottom
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = params(child)
            total += lp.topMargin + lp.bottomMargin
            if (child === scroll) continue
            if (child !== actions) {
                val childWidth = max(0, innerWidth - lp.leftMargin - lp.rightMargin)
                val widthSpec = when {
                    lp.width == LayoutParams.MATCH_PARENT ->
                        MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY)
                    lp.width >= 0 ->
                        MeasureSpec.makeMeasureSpec(min(lp.width, childWidth), MeasureSpec.EXACTLY)
                    else -> MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.AT_MOST)
                }
                val heightSpec = if (lp.height >= 0) {
                    MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                } else {
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                }
                child.measure(widthSpec, heightSpec)
            }
            total += child.measuredHeight
        }
        return total
    }

    private fun params(view: View): LinearLayout.LayoutParams = view.layoutParams as LinearLayout.LayoutParams

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val NORMAL = 0
        private const val COMPACT = 1
        private const val DETAILS_IN_SCROLL = 2
        private const val ALL_IN_SCROLL = 3
    }
}
