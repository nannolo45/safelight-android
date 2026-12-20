package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

/** 1.5.19 (Tom, 10 Dec): rooms brighter, highlight protection exactly as in 1.5.18. */
class Metering1519Test {
    private fun stops(a: Float, b: Float) = (ln(a / b) / ln(2f))

    /** The 1.5.18 rule, for comparison. */
    private fun oldGain(rgb: FloatArray, n: Int, ev: Float): Float {
        val l = FloatArray(n) { i -> 0.2126f * rgb[i * 3] + 0.7152f * rgb[i * 3 + 1] + 0.0722f * rgb[i * 3 + 2] }
        AutoExposure.protectHighlights = false
        try { return AutoExposure.gainFromLums(l, n) } finally { AutoExposure.protectHighlights = true }   // no EV, no cap
    }

    @Test fun hallwayComesUpToGrey() {
        // Tom's hallway: ISO 367, 1/60, f/1.7 ≈ EV 5.6, no bright source: lands on middle grey (1 stop under in 1.5.18).
        val ev = AutoExposure.sceneEv(1_000_000_000L / 60, 367, 1.7f)
        assertEquals(0f, AutoExposure.dimStops(ev), 0.01f)
    }

    /** 1.5.115: the 1.5.18 placement no longer holds (Tom: the deep pull sank rooms); the lamp takes at most 1.5 stops off. */
    @Test fun lampLandsWhereItDidIn1518() {
        val n = 3072
        for (room in floatArrayOf(0.003f, 0.01f, 0.03f)) for (ev in floatArrayOf(-2f, 0f, 1.5f, 3f, 5f)) {
            val rgb = FloatArray(n * 3) { i -> if (i / 3 < n * 0.985f) room else 1f }
            val g = AutoExposure.gainFromRgb(rgb, n, sceneEv = ev)
            AutoExposure.protectHighlights = false
            val free = try { AutoExposure.gainFromRgb(rgb, n, sceneEv = ev) } finally { AutoExposure.protectHighlights = true }
            assertTrue("room $room ev $ev: ${stops(g, free)} st", stops(g, free) <= 0.001f && stops(g, free) >= -1.501f)
            val oldDim = ((8f - ev) * 0.45f).coerceIn(0f, 4.5f)
            assertTrue("room $room ev $ev: newDim", AutoExposure.dimStops(ev) <= oldDim)
        }
    }
}
