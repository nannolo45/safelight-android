package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/**
 * 1.5.62 (Tom, 13 Dec recording, min shutter 1/60): the shutter sat at 1/60 from ISO 1456 in the dim room to ISO 100
 * facing the window. Now below ISO 800 more light also buys shutter speed.
 */
class MinShutter1562Test {
    private fun ae(min: Long) = PhotoAe(55_466L, 32_000_000_000L, 100, 6400).also { it.minShutterNs = min }
    private fun stops(a: Double, b: Double) = ln(a / b) / ln(2.0)

    @Test fun dimRoomKeepsTheMinimum() {
        val a = ae(16_666_667L); a.start(16_666_667L, 1456)
        assertEquals(16_666_667L to 1456, a.split())
    }

    @Test fun windowLightGetsAFasterShutter() {
        val a = ae(16_666_667L)
        a.start(16_666_667L, 100)                     // what 1.5.61 showed: 1/60 at ISO 100
        val (e, i) = a.split()
        assertTrue("exp $e", e in 5_600_000L..6_100_000L)   // ≈ 1/170 s
        assertTrue("iso $i", i in 270..300)
        a.start(16_666_667L, 191)                     // 1/60 at ISO 191 → ≈ 1/125
        assertTrue("exp ${a.split().first}", a.split().first in 7_800_000L..8_400_000L)
    }

    @Test fun programIsContinuousAndMonotonic() {
        for (min in listOf(0L, 1_000_000L, 8_000_000L, 16_666_667L, 33_333_333L)) {
            val a = ae(min)
            var p = 55_466.0 * 100
            var last = 0L to 0
            while (p < 33_333_333.0 * 6400) {
                a.start(1L, 1); a.start((p / 100).toLong(), 100)
                val (e, i) = a.split()
                assertTrue("min $min p $p: $e/$i keeps the product", abs(stops(e.toDouble() * i, a.product)) < 0.03)
                assertTrue("min $min: shutter never shortens as light falls", e >= last.first)
                assertTrue("min $min: ISO never drops as light falls", i >= last.second)
                if (min > 0L && e > min) assertEquals(6400, i)
                last = e to i
                p *= 1.05
            }
        }
    }
}
