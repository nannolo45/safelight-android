package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/** 1.5.57: Tom's concert photo: RAW develops from the frame's measured white, the loop catches up faster. */
class Wb1557Test {
    /** A Bayer frame (RGGB) of a lamp-lit room: mostly a cream wall at R/G 1.05, B/G 0.28, plus red and blue things. */
    private fun frame(): RawFrame {
        val w = 512; val h = 384
        val data = ShortArray(w * h)
        val rnd = java.util.Random(3)
        for (y in 0 until h) for (x in 0 until w) {
            val zone = x * 10 / w
            val (r, b) = when (zone) { 0, 1 -> 2.2f to 0.15f; 9 -> 0.5f to 0.9f; else -> 1.05f to 0.28f }
            val g = 0.15f + 0.25f * y / h
            val v = when { y % 2 == 0 && x % 2 == 0 -> g * r; y % 2 == 1 && x % 2 == 1 -> g * b; else -> g }
            data[y * w + x] = (64 + (v * (1 + 0.02f * rnd.nextGaussian().toFloat())) * 959).toInt().coerceIn(0, 1023).toShort()
        }
        return RawFrame(w, h, data, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f, floatArrayOf(1f, 1f, 1f, 1f),
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)
    }

    @Test fun neutralFoundFromFarStarts() {
        val f = frame()
        for (s in listOf(floatArrayOf(0.7f, 1f, 0.4f), floatArrayOf(0.8f, 1f, 0.355f), floatArrayOf(1.3f, 1f, 0.25f), floatArrayOf(1.05f, 1f, 0.28f))) {
            val n = RawNeutral.estimate(f, s)
            assertEquals("R/G from ${s.toList()}", 1.05f, n[0], 0.04f)
            assertEquals("B/G from ${s.toList()}", 0.28f, n[2], 0.015f)
        }
    }

    @Test fun tooFarFromTheGainsKeepsThem() {
        val s = floatArrayOf(3f, 1f, 0.1f)
        val n = RawNeutral.estimate(frame(), s)
        assertTrue(n.contentEquals(s) || (abs(ln(n[0] / 3f)) <= RawNeutral.MAX_MOVE && abs(ln(n[2] / 0.1f)) <= RawNeutral.MAX_MOVE))
    }

    @Test fun loopAdoptsThePhotosGainsOnlyWhenTheyDiffer() {
        val wb = PhotoWb(floatArrayOf(1.2f, 1f, 2.8f))
        assertFalse(wb.adopt(1.22f, 2.85f))
        assertTrue(wb.adopt(0.95f, 3.6f))
        assertEquals(0.95f, wb.gains[0], 1e-6f); assertEquals(3.6f, wb.gains[2], 1e-6f)
    }

    @Test fun bigCastClosesFasterSmallStaysSlow() {
        val big = PhotoWb(floatArrayOf(1f, 1f, 1f)).also { it.keepWarm = 0f }
        big.step(1.0f, 0f, 6500f)
        assertEquals(PhotoWb.FAST_STEP, ln(big.gains[2] / big.gains[0]), 1e-4f)
        val small = PhotoWb(floatArrayOf(1f, 1f, 1f)).also { it.keepWarm = 0f }
        small.step(0.2f, 0f, 6500f)
        assertTrue(ln(small.gains[2] / small.gains[0]) <= PhotoWb.MAX_STEP + 1e-4f)
    }
}
