package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.ln

/** 1.2.0: white balance refinement. */
class AutoWb120Test {
    /** A room: neutral walls (most of it) plus a few strongly coloured objects, all under a cast of [castLn] = ln(R/B). */
    private fun room(castLn: Float, seed: Long = 1): FloatArray {
        val r = Random(seed); val n = 3000
        val k = kotlin.math.exp(castLn / 2.0).toFloat()
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            val l = 0.02f + 0.3f * r.nextFloat()
            var rr = l; var gg = l; var bb = l
            when (i % 10) { 7 -> { rr *= 3f; bb *= 0.4f }   // red object
                            8 -> { gg *= 1.8f; rr *= 0.6f }  // green plant
                            9 -> { bb *= 2.5f } }            // blue vase
            out[i * 3] = rr * k; out[i * 3 + 1] = gg; out[i * 3 + 2] = bb / k
        }
        return out
    }

    @Test fun measuresTheCastNotTheObjects() {
        assertEquals(0f, AutoWb.cast(room(0f), 3000), 0.06f)
        assertEquals(0.7f, AutoWb.cast(room(0.7f), 3000), 0.1f)
        assertEquals(-0.4f, AutoWb.cast(room(-0.4f), 3000), 0.1f)
    }

    @Test fun removesMostOfAWarmCast() {
        AutoWb.strength = 0.6f
        val cast = AutoWb.cast(room(0.7f), 3000)
        val shift = AutoWb.shiftFor(cast)
        assertTrue(shift < 0f)
        // What's left after the look's gains: about 40 % of the cast.
        val g = Look(warm = shift).wbGains()
        val left = cast + ln(g[0] / g[2])
        assertEquals(0.4 * cast, left.toDouble(), 0.05)
    }

    @Test fun limitsAndOff() {
        AutoWb.strength = 0.6f
        assertEquals(0f, AutoWb.shiftFor(0.02f), 0f)                       // tiny casts stay
        assertEquals(-AutoWb.MAX_SHIFT, AutoWb.shiftFor(5f), 0f)            // capped
        assertEquals(0f, AutoWb.warmShift(room(0.7f), 3000, enabled = false), 0f)
        AutoWb.strength = 0f
        try { assertEquals(0f, AutoWb.warmShift(room(0.7f), 3000), 0f) } finally { AutoWb.strength = 0.6f }
        assertTrue(AutoWb.cast(FloatArray(30), 10).isNaN())                 // black frame: no opinion
    }
}
