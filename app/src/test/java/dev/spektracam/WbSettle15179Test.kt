package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/** 1.5.178: a new own-WB loop that starts far off (Tom's cyan preview after an update) settles in a second or two. */
class WbSettle15179Test {
    /** Runs the loop on a scene whose true cast is [cast] ln R/B at the start gains; returns the cast left after [n] meters. */
    private fun left(wb: PhotoWb, cast: Float, n: Int): Float {
        val r0 = ln(wb.gains[2] / wb.gains[0])
        var e = cast
        repeat(n) { wb.step(e, 0f, 6500f); e = cast + (ln(wb.gains[0] / wb.gains[2]) + r0) }
        return e
    }

    @Test fun badStartSettlesQuickly() {
        val wb = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
        val e = left(wb, -1.2f, 12)  // 12 meters ≈ 1.6 s
        assertTrue("cast left $e", abs(e) < PhotoWb.FAST_AT + 0.01f)
    }

    @Test fun withoutSettlingTheSameStartIsStillFarOff() {
        val wb = PhotoWb(floatArrayOf(1f, 1f, 1f)).also { it.keepWarm = 0f }
        assertTrue(abs(left(wb, -1.2f, 12)) > 0.4f)
    }

    @Test fun settlingEndsAndSmallCastsStaySlow() {
        val wb = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
        wb.step(0.2f, 0f, 6500f)
        assertTrue(ln(wb.gains[2] / wb.gains[0]) <= PhotoWb.MAX_STEP + 1e-4f)
        val later = PhotoWb(floatArrayOf(1f, 1f, 1f), settle = true).also { it.keepWarm = 0f }
        repeat(PhotoWb.SETTLE_METERS) { later.step(0f, 0f, 6500f) }
        val before = ln(later.gains[2] / later.gains[0])
        later.step(1.0f, 0f, 6500f)
        assertEquals(PhotoWb.FAST_STEP, ln(later.gains[2] / later.gains[0]) - before, 1e-4f)
    }
}
