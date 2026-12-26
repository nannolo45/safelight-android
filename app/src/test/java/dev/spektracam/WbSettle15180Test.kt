package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/**
 * 1.5.179/180: a new own-WB loop that starts far off (Tom's cyan preview after an update) corrects once, quickly,
 * and does not hunt even when the meter sees new gains a few meters late.
 */
class WbSettle15180Test {
    /** Casts the meter reports on a scene whose cast at the start gains is [cast], seeing gains [delay] meters late. */
    private fun casts(wb: PhotoWb, cast: Float, n: Int, delay: Int): List<Float> {
        val r0 = ln(wb.gains[2] / wb.gains[0])
        val seen = ArrayDeque(List(delay + 1) { 0f })
        val out = ArrayList<Float>()
        repeat(n) {
            val e = cast + seen.first(); out += e
            wb.step(e, 0f, 6500f)
            seen.removeFirst(); seen.addLast(ln(wb.gains[0] / wb.gains[2]) + r0)
        }
        return out
    }

    @Test fun badStartCorrectsWithinASecond() {
        for (d in 0..5) {
            val wb = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
            val e = casts(wb, -1.2f, PhotoWb.SETTLE_SKIP + PhotoWb.SETTLE_READS + d + 1, d).last()
            assertTrue("delay $d: cast left $e", abs(e) < PhotoWb.FAST_AT)
        }
    }

    @Test fun neverHuntsWhateverTheDelay() {
        for (d in 0..5) for (c in listOf(-1.2f, -0.5f, 0.9f)) {
            val wb = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
            val e = casts(wb, c, 60, d)
            val flips = e.zipWithNext().count { (a, b) -> abs(a) > PhotoWb.DEAD && abs(b) > PhotoWb.DEAD && (a > 0) != (b > 0) }
            assertTrue("delay $d cast $c: $e", flips <= 1)
            assertTrue("delay $d cast $c overshoot: $e", e.all { (it > 0) == (c > 0) || abs(it) < abs(c) * 0.3f })
        }
    }

    @Test fun smallStartCastIsLeftToTheSlowLoop() {
        val wb = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
        repeat(PhotoWb.SETTLE_SKIP + PhotoWb.SETTLE_READS) { wb.step(0.2f, 0f, 6500f) }
        assertEquals(0f, ln(wb.gains[2] / wb.gains[0]), 1e-6f)
        wb.step(1.0f, 0f, 6500f)
        assertEquals(PhotoWb.FAST_STEP, ln(wb.gains[2] / wb.gains[0]), 1e-4f)
    }
}
