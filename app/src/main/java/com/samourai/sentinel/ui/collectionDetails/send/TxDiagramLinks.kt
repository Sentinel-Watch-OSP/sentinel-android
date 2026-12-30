package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.samourai.sentinel.R
import kotlin.math.atan2

/**
 * #644 slice 1: Sparrow-style connectors between the diagram's sides.
 *
 * A vertical axis down the middle; one cubic bezier per visible slot,
 * inputs fanning in from the left edge, outputs fanning out to the
 * right. Each curve ends in a size-indicator circle whose radius is
 * that slot's share of the total (Sparrow's
 * RELATIVE_SIZE_MAX_RADIUS shape, capped at 7dp) - the shape of the
 * transaction at a glance.
 *
 * Slots are data, not views: [setSlots] takes the sats of each painted
 * row, in paint order, one list per side.
 *
 * #729: rows keep their natural heights, so a row grown by its
 * collection chips is taller than its neighbours. [setAnchors] hands
 * in, per side, the y of each row's FIRST line (the label and amount
 * line, measured by TxDiagramColumnLayout), and each arm lands there,
 * on the text it belongs to, not on the row's midpoint. The arms fan
 * out of the spine at equal angles ([fanAngles]): the outermost arm on
 * each side leaves along its own chord and the arms between are spread
 * evenly between the two, so the fan reads even when one row is
 * taller. Without anchors (before the first measured layout) each
 * side falls back to equal bands, row i at (i + 0.5) / count.
 *
 * QA #666 item 5: [setSlots]'s [highlightSlot] is the one output slot
 * - the fee branch, while the high-fee warning fires - whose curve and
 * circle paint amber instead of grey. The radius stays the size
 * encoding either way; the screen decides which slot, this view paints
 * the color it is handed.
 *
 * Pure canvas: no state besides the slot lists, one reused [Path],
 * no string resources - TalkBack reads the card's contentDescription,
 * which the screen composes from the same rows.
 */
internal class TxDiagramLinks @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var inputSlots: List<Long> = emptyList()
    private var outputSlots: List<Long> = emptyList()
    private var totalSats: Long = 0L

    /** #729: measured first-line y per row, or null for equal bands. */
    private var inputAnchors: List<Float>? = null
    private var outputAnchors: List<Float>? = null

    // #729: geometry resolved off the draw path, so onDraw never allocates.
    private var inputYs = FloatArray(0)
    private var outputYs = FloatArray(0)
    private var inputAngles = DoubleArray(0)
    private var outputAngles = DoubleArray(0)

    /** QA #666 item 5: the amber slot, or -1 when none paints. */
    private var highlightSlot: Int = -1

    private val lineColor = ContextCompat.getColor(context, R.color.md_grey_500)
    private val amberColor = ContextCompat.getColor(context, R.color.md_amber_500)

    private val path = Path()

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        strokeCap = Paint.Cap.ROUND
    }

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor
        style = Paint.Style.FILL
    }

    // QA #666 item 5: the fee branch's amber pair - same stroke, cap
    // and fill as the grey pair, warning color. Pre-allocated with
    // the rest: onDraw never allocates.
    private val highlightCurvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amberColor
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        strokeCap = Paint.Cap.ROUND
    }

    private val highlightCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amberColor
        style = Paint.Style.FILL
    }

    /**
     * Slot sats in paint order, one list per side, no padding slots.
     * The fee rides the output side (Sparrow's fee is the last output
     * branch); the aggregate "N more..." row rides whichever side it
     * summarizes. [highlightSlot] is the one output slot that paints
     * amber - the fee branch while the high-fee warning fires - or -1
     * when none does. Call on the main thread; the card repaints
     * itself.
     */
    fun setSlots(
        inputs: List<Long>,
        outputs: List<Long>,
        totalSats: Long,
        highlightSlot: Int = -1,
    ) {
        inputSlots = inputs
        outputSlots = outputs
        this.totalSats = totalSats
        this.highlightSlot = highlightSlot
        // New slots: anchors measured for the old rows no longer apply.
        inputAnchors = null
        outputAnchors = null
        resolveGeometry()
        invalidate()
    }

    /**
     * #729: the y (in this view's pixels) of each row's first line, one
     * list per side in paint order. A side whose list does not match
     * its slot count falls back to equal bands. Call on the main thread
     * after [setSlots], whenever the columns are laid out.
     */
    fun setAnchors(inputs: List<Float>, outputs: List<Float>) {
        inputAnchors = inputs
        outputAnchors = outputs
        resolveGeometry()
        invalidate()
    }

    /** #729: drop the measured anchors (first layout, width still unknown). */
    fun clearAnchors() {
        inputAnchors = null
        outputAnchors = null
        resolveGeometry()
        invalidate()
    }

    /** #729: the arm end y values in use, inputs then outputs. For tests. */
    internal fun armYs(): Pair<List<Float>, List<Float>> = inputYs.toList() to outputYs.toList()

    /** #729: the departure angles in use, inputs then outputs. For tests. */
    internal fun armAngles(): Pair<List<Double>, List<Double>> =
        inputAngles.toList() to outputAngles.toList()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resolveGeometry()
    }

    private fun resolveGeometry() {
        inputYs = sideYs(inputSlots.size, inputAnchors)
        outputYs = sideYs(outputSlots.size, outputAnchors)
        val run = width * 0.5f
        val junction = height * 0.5f
        inputAngles = fanAngles(inputYs.toList(), junction, run).toDoubleArray()
        outputAngles = fanAngles(outputYs.toList(), junction, run).toDoubleArray()
    }

    private fun sideYs(count: Int, anchors: List<Float>?): FloatArray =
        if (anchors != null && anchors.size == count) {
            anchors.toFloatArray()
        } else {
            FloatArray(count) { rowCenter(it, count) }
        }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        val centerX = width * 0.5f
        val centerY = height * 0.5f

        canvas.drawLine(centerX, 0f, centerX, height.toFloat(), axisPaint)

        // Inputs: left edge in to the axis, circle at the curve's start.
        if (inputYs.size == inputSlots.size && inputAngles.size == inputSlots.size) {
            inputSlots.forEachIndexed { index, sats ->
                val radius = circleRadius(sats)
                val y = inputYs[index]
                val startX = radius
                val run = centerX - startX
                val tan = kotlin.math.tan(inputAngles[index]).toFloat()
                path.reset()
                path.moveTo(startX, y)
                path.cubicTo(
                    centerX - ARM_FLAT * run, y,
                    centerX - ARM_DEPART * run, centerY + ARM_DEPART * run * tan,
                    centerX, centerY,
                )
                canvas.drawPath(path, curvePaint)
                if (radius > 0f) {
                    canvas.drawCircle(startX, y, radius, circlePaint)
                }
            }
        }

        // Outputs: axis out to the right edge, circle at the curve's end.
        if (outputYs.size == outputSlots.size && outputAngles.size == outputSlots.size) {
            outputSlots.forEachIndexed { index, sats ->
                val radius = circleRadius(sats)
                val y = outputYs[index]
                val endX = width - radius
                val run = endX - centerX
                val tan = kotlin.math.tan(outputAngles[index]).toFloat()
                // QA #666 item 5: the highlighted slot's whole branch -
                // curve and circle - goes amber together.
                val highlight = index == highlightSlot
                path.reset()
                path.moveTo(centerX, centerY)
                path.cubicTo(
                    centerX + ARM_DEPART * run, centerY + ARM_DEPART * run * tan,
                    centerX + ARM_FLAT * run, y,
                    endX, y,
                )
                canvas.drawPath(path, if (highlight) highlightCurvePaint else curvePaint)
                if (radius > 0f) {
                    canvas.drawCircle(
                        endX, y, radius,
                        if (highlight) highlightCirclePaint else circlePaint,
                    )
                }
            }
        }
    }

    /** Share of the total, Sparrow's shape: share * 6 + 1, capped at 7dp. */
    private fun circleRadius(sats: Long): Float {
        if (totalSats <= 0L || sats <= 0L) return 0f
        val raw = (sats * (MAX_RADIUS_DP - 1) / totalSats) + 1
        return dp(raw.coerceAtMost(MAX_RADIUS_DP).toFloat())
    }

    private fun rowCenter(index: Int, count: Int): Float =
        if (count == 0) 0f else height * (index + 0.5f) / count

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        /** Sparrow's RELATIVE_SIZE_MAX_RADIUS. */
        const val MAX_RADIUS_DP = 7L

        /**
         * #729: the arm's spine-side handle, as a share of the run,
         * laid along the arm's fan angle, so the arm leaves the spine
         * at exactly that angle.
         */
        const val ARM_DEPART = 0.35f

        /**
         * #729: the arm's row-side handle, as a share of the run from
         * the spine, on the row's own y, so the arm arrives level on
         * its row's first line.
         */
        const val ARM_FLAT = 0.5f
    }
}

/**
 * #729: the angle (radians, positive downward) each arm leaves the
 * spine at, for arm ends at [ends] (top to bottom), a spine junction
 * at [junctionY] and a horizontal [run] from the spine to the ends.
 *
 * One arm leaves along its own chord. Several arms: the first and the
 * last leave along their own chords and every arm between is spaced
 * at equal angular steps between them, whatever the vertical gaps
 * between the rows - so a taller row does not leave a visibly wider
 * gap in the fan. An empty side, or a run that is not positive, has
 * no angles to give (all level).
 */
internal fun fanAngles(ends: List<Float>, junctionY: Float, run: Float): List<Double> {
    if (ends.isEmpty()) return emptyList()
    if (run <= 0f) return List(ends.size) { 0.0 }
    val first = atan2((ends.first() - junctionY).toDouble(), run.toDouble())
    if (ends.size == 1) return listOf(first)
    val last = atan2((ends.last() - junctionY).toDouble(), run.toDouble())
    val step = (last - first) / (ends.size - 1)
    return List(ends.size) { first + it * step }
}
