package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * #729: a minimal flow layout for a diagram row's collection chips.
 *
 * Children sit side by side, start to end, and wrap to a new line
 * when the next one does not fit. Each child is measured AT_MOST the
 * available width, so a single chip wider than the row ellipsizes
 * inside its own pill instead of overflowing. RTL mirrors the lines.
 *
 * Kept in-house rather than a ChipGroup so the chips stay plain,
 * non-interactive views with no list semantics for TalkBack: they are
 * names, and the row they sit in is the one focusable unit.
 */
internal class TxDiagramChipFlow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    /** Gap between chips on a line, and between lines, in pixels. */
    var spacing: Int = (3 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val available = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingStart - paddingEnd).coerceAtLeast(0)
        }
        val childWidthSpec = if (available == Int.MAX_VALUE) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
        }
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var lineWidth = 0
        var lineHeight = 0
        var widest = 0
        var height = 0
        var lines = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            child.measure(childWidthSpec, childHeightSpec)
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (lineWidth > 0 && lineWidth + spacing + w > available) {
                height += lineHeight + spacing
                widest = maxOf(widest, lineWidth)
                lineWidth = 0
                lineHeight = 0
            }
            if (lineWidth == 0 && lineHeight == 0) lines++
            lineWidth = if (lineWidth == 0) w else lineWidth + spacing + w
            lineHeight = maxOf(lineHeight, h)
        }
        if (lines > 0) {
            height += lineHeight
            widest = maxOf(widest, lineWidth)
        }
        val measuredWidth = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> minOf(widthSize, widest + paddingStart + paddingEnd)
            else -> widest + paddingStart + paddingEnd
        }
        val measuredHeight = resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val available = (width - paddingStart - paddingEnd).coerceAtLeast(0)
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        var x = 0
        var y = paddingTop
        var lineHeight = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (x > 0 && x + spacing + w > available) {
                y += lineHeight + spacing
                x = 0
                lineHeight = 0
            }
            val start = if (x == 0) 0 else x + spacing
            val left = if (rtl) width - paddingEnd - start - w else paddingStart + start
            child.layout(left, y, left + w, y + h)
            x = start + w
            lineHeight = maxOf(lineHeight, h)
        }
    }

    /** The number of lines the children wrapped to in the last layout. For tests. */
    internal fun lineCount(): Int {
        val tops = HashSet<Int>()
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility != View.GONE) tops += child.top
        }
        return tops.size
    }
}
