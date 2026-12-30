package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.atan2

/**
 * #729: the connector fan. Arms leave the spine at equal angular steps
 * between the two outermost arms, each of which leaves along its own
 * chord, whatever the gaps between the rows.
 */
class TxDiagramLinksGeometryTest {

    private val eps = 1e-9

    @Test
    fun `one arm leaves along its own chord`() {
        val angles = fanAngles(listOf(30f), junctionY = 50f, run = 20f)
        assertEquals(listOf(atan2(-20.0, 20.0)), angles)
        assertEquals(listOf(0.0), fanAngles(listOf(50f), 50f, 20f))
    }

    @Test
    fun `outermost arms follow their chords and the rest are evenly spaced`() {
        // Uneven ends: a tall chip row on top leaves a wider gap.
        val ends = listOf(12f, 62f, 86f, 110f)
        val angles = fanAngles(ends, junctionY = 61f, run = 20f)
        assertEquals(atan2(12.0 - 61.0, 20.0), angles.first(), eps)
        assertEquals(atan2(110.0 - 61.0, 20.0), angles.last(), eps)
        val step = angles[1] - angles[0]
        for (index in 1 until angles.size) {
            assertEquals(step, angles[index] - angles[index - 1], eps)
        }
        // not the chord angles: the middle arms are re-spaced
        val chord1 = atan2(62.0 - 61.0, 20.0)
        assert(kotlin.math.abs(angles[1] - chord1) > 0.05)
    }

    @Test
    fun `even ends give symmetric angles with a level middle arm`() {
        val angles = fanAngles(listOf(10f, 30f, 50f), junctionY = 30f, run = 20f)
        assertEquals(-angles[2], angles[0], eps)
        assertEquals(0.0, angles[1], eps)
    }

    @Test
    fun `empty side and a non-positive run have nothing to fan`() {
        assertEquals(emptyList<Double>(), fanAngles(emptyList(), 10f, 20f))
        assertEquals(listOf(0.0, 0.0), fanAngles(listOf(1f, 2f), 10f, 0f))
    }
}
